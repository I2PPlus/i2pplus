package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Reading a stat as a per-second rate instead of as a per-event average.
 *
 * <p>The bandwidth half of the bandwidth-delay floor was fed {@code bw.sendBps}, which
 * is every byte the router put on the wire. On a measured router 96 % of that was
 * transit: 1,418,992 B/s against the 14,716 B/s our own streams sent, so the floor was
 * sized 96x too wide and a ceiling that no stream of ours approached still looked
 * justified. The obvious replacement is not the average of
 * {@code stream.con.lifetimeBytesSent} either - that stat is one event per closed
 * stream holding the stream's whole byte count, so its average is bytes per stream and
 * read 10.28 live, because most streams that close are handshakes. Totals divided by
 * event time is the same measurement in the unit the rule asks for.
 *
 * <p>The helper is pure, so no stat manager is required.
 *
 * @since 0.9.72+
 */
public class TunerSendRateTest {

    /** <p>Runs the rate cases; it holds no state. */
    public TunerSendRateTest() {}

    /**
     * <p>The units, pinned with numbers whose answer is knowable by hand: 500,000
     * bytes accrued over 100 seconds of stream time is 5,000 B/s, not 500,000 and not
     * 5,000,000. A factor of 1000 in either direction moves a bandwidth-delay floor by
     * three orders of magnitude, which is the difference between a ceiling of 4
     * messages and one of 4,000.
     */
    @Test
    public void totalsOverEventTimeIsAByteWeightedRate() {
        assertEquals(5000.0d, Tuner.bytesPerSecond(500_000.0d, 100_000L), 0.0d);
        // one second of stream time
        assertEquals(14_716.0d, Tuner.bytesPerSecond(14_716.0d, 1000L), 0.0d);
        // sub-second stream time stays a rate rather than rounding to zero, which is
        // the failure mode of doing this arithmetic by hand in seconds
        assertEquals(20_000.0d, Tuner.bytesPerSecond(100.0d, 5L), 0.0d);
    }

    /**
     * <p>Why the average of the same stat is not a rate. A window holding one
     * handshake that sent 40 bytes over 200ms and one transfer that sent 500,000 bytes
     * over 100s averages 250,020 bytes per stream - a number with no unit that can be
     * multiplied by a round trip - while the byte-weighted rate is 4,990 B/s. The
     * average is dominated by whichever stream happened to be largest; the rate is
     * dominated by whichever stream ran longest.
     */
    @Test
    public void aPerEventAverageIsNotARate() {
        double total = 40.0d + 500_000.0d;
        long eventTimeMs = 200L + 100_000L;
        double rate = Tuner.bytesPerSecond(total, eventTimeMs);
        double perStreamAverage = total / 2;
        assertTrue("the rate must be the smaller number here", rate < perStreamAverage);
        assertEquals(4990.4d, rate, 0.1d);
    }

    /**
     * <p>An empty window and a window that recorded no time both read NaN, never zero.
     * Zero would be a measurement of an idle pipe and would let the floor pull a
     * ceiling down to the recovery minimum on the strength of nothing having been
     * measured; NaN is read as "no floor" by the caller.
     */
    @Test
    public void noTimeToDivideByIsNotAZeroRate() {
        assertTrue(Double.isNaN(Tuner.bytesPerSecond(0.0d, 0L)));
        assertTrue(Double.isNaN(Tuner.bytesPerSecond(500_000.0d, 0L)));
        assertTrue(Double.isNaN(Tuner.bytesPerSecond(500_000.0d, -1L)));
        // a negative total is not a measurement either
        assertTrue(Double.isNaN(Tuner.bytesPerSecond(-1.0d, 1000L)));
        // zero bytes over real time IS a measurement: an idle window
        assertEquals(0.0d, Tuner.bytesPerSecond(0.0d, 60_000L), 0.0d);
    }

    /**
     * <p>The live disagreement, kept as arithmetic so the magnitude of the bug stays
     * visible: the router-wide send rate and our own streams' byte-weighted rate were
     * 96x apart, and at a 738 ms round trip over a 1,812 B message that is a floor of
     * 577 messages against 6.
     */
    @Test
    public void theTransitShareInflatesTheFloorByTwoOrdersOfMagnitude() {
        double rttMs = 738.0d;
        int messageSize = 1812;
        double transitIncluded = 1_418_992.0d;
        double ourStreams = 14_716.0d;
        double bdpTransit = transitIncluded * (rttMs / 1000.0d) / messageSize;
        double bdpOurs = ourStreams * (rttMs / 1000.0d) / messageSize;
        assertTrue("the transit-inflated floor must dwarf ours",
                   bdpTransit / bdpOurs > 90.0d);
        assertTrue("our own pipe must sit under the shipped default of 1,024",
                   bdpOurs < 1024.0d);
    }
}
