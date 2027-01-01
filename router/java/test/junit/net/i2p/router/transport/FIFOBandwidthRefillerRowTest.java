package net.i2p.router.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Pins how {@link FIFOBandwidthRefiller} lays out its status dump.
 *
 * <p>The refill loop wrote the four rates and the limiter's own tally with hand-placed
 * continuation markers at both call sites, and the backlog pair spelled its outcome inside
 * the finding string - so the two rows could drift apart, and joining the outcome to the
 * rates put a second arrow in front of them. The helpers hand the parts to
 * {@link net.i2p.util.Log#packRow} and take the outcome as its own argument, and the
 * comparison key that decides whether the dump is written at all is built from the same
 * rate segments the row prints.
 *
 * @since 0.9.72+
 */
public class FIFOBandwidthRefillerRowTest {

    /**
     * <p>Runs the cases. Every row under test is a static of the refiller taking strings,
     * so no limiter, refill thread or router context is needed.
     */
    public FIFOBandwidthRefillerRowTest() {
    }

    /** <p>The two steady-state rates as one segment, as a 40/10 KBps router writes them. */
    private static final String RATES = "Rate in: 40KB/s * Rate out: 10KB/s";

    /** <p>The two burst rates as one segment. */
    private static final String BURST = "Burst rate in: 2000KB/s * Burst rate out: 512KB/s";

    /** <p>The limiter's own tally, as {@code getStatus()} renders it - one line. */
    private static final String LIMITER =
            "Available: 40960/10240 * Max: 40960/10240 * " +
            "Burst: 2048000/524288 * Burst max: 2048000/524288";

    /**
     * <p>The four rates are the comparison key whatever shape the dump writes them in, so
     * the key is the two rate segments joined - and the limiter's tally, which moves on
     * every refill pass, is left out of it.
     */
    @Test
    public void theKeyIsTheFourRatesNotTheTally() {
        assertEquals(RATES + " * " + BURST, FIFOBandwidthRefiller.statusKey(RATES, BURST));
        assertFalse("the limiter tally is not part of the key",
                    FIFOBandwidthRefiller.statusKey(RATES, BURST).contains("Available:"));
    }

    /**
     * <p>A rate change has no separate outcome, so the new rates are the finding and sit
     * after the arrow; the burst and the limiter tally follow.
     */
    @Test
    public void theRateChangeRowPutsTheRatesAfterTheArrow() {
        String[] lines = FIFOBandwidthRefiller.statusRow("Bandwidth limits changed", "",
                                                         RATES, BURST, LIMITER).split("\n");
        assertEquals(lines[0], 3, lines.length);
        assertEquals("Bandwidth limits changed -> " + RATES, lines[0]);
        assertEquals("* " + BURST, lines[1]);
        assertEquals("* " + LIMITER, lines[2]);
    }

    /**
     * <p>The exhausted and recovered rows name the outcome after the arrow and keep the
     * rates beside it, and each carries exactly one arrow - the outcome used to ride
     * inside the finding string, which put a second one in front of the rates.
     */
    @Test
    public void theBacklogRowsNameTheOutcomeWithOneArrow() {
        String exhausted = FIFOBandwidthRefiller.statusRow("Bandwidth allowance exhausted",
                                                           "Senders are queued", RATES, BURST,
                                                           LIMITER);
        String recovered = FIFOBandwidthRefiller.statusRow("Bandwidth allowance recovered",
                                                           "Senders are released", RATES, BURST,
                                                           LIMITER);
        assertTrue(exhausted, exhausted.startsWith(
                "Bandwidth allowance exhausted -> Senders are queued * " + RATES));
        assertTrue(recovered, recovered.startsWith(
                "Bandwidth allowance recovered -> Senders are released * " + RATES));
        assertEquals(exhausted, 1, exhausted.split("->", -1).length - 1);
        assertEquals(recovered, 1, recovered.split("->", -1).length - 1);
    }

    /**
     * <p>Every rendered line stays inside the page and no line ends with a dangling arrow,
     * whatever the limiter tally holds.
     */
    @Test
    public void everyLineKeepsThePage() {
        String row = FIFOBandwidthRefiller.statusRow("Bandwidth limits changed", "",
                                                     RATES, BURST, LIMITER);
        for (String line : row.split("\n")) {
            assertTrue(line + " (" + line.length() + ')', line.length() <= 100);
            assertFalse("dangling arrow: " + line, line.endsWith("->"));
        }
    }
}
