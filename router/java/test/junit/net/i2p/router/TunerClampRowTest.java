package net.i2p.router;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>The two rows the Tuner writes when something other than a parameter's own rule
 * chose this cycle's value - the pair ordering, and the floor the parameter's RTT
 * signal imposes.
 * <p>Both used to be written as {@code Held target 500 to 850 for udp.peer.initRTO}
 * and {@code Raised target 900 to RTT floor 3000 for i2p.streaming.initialResendDelay}
 * - no arrow, no cause, and two numbers with nothing saying which was asked for and
 * which was forced. Over a 24-minute window with {@code Tuner} at DEBUG those two
 * shapes were 79 rows, the Tuner's second-largest family, and a reader comparing one
 * against the change line above it could not tell a clamp from a floor.
 *
 * @since 0.9.72+
 */
public class TunerClampRowTest {

    /** <p>The longest name in {@code Tuner.ORDER_INVARIANTS}. */
    private static final String LONG_NAME = "profileOrganizer.minHighCapacityPeers";

    /**
     * <p>Runs the cases. Both rows are statics taking the numbers as arguments, so no
     * Tuner, parameter or context is needed.
     */
    public TunerClampRowTest() {
    }

    /**
     * <p>The pair row says which value was asked for and which one the order partner
     * left, in that order, and names the partner's value as the cause - the clamp is
     * pressed against it, so it is the number that explains where the value sits.
     */
    @Test
    public void pairRowSaysWhatWasAskedAndWhatMovedIt() {
        String row = Tuner.BaseParam.pairClampRow("udp.peer.initRTO", 500, 850, 900);
        assertTrue(row, row.startsWith("Clamped udp.peer.initRTO from 500 to 850 -> "));
        assertTrue("the cause follows the arrow: " + row,
                   row.contains("Its order partner is at 900"));
        assertFalse("no for-name tail: " + row, row.endsWith("for udp.peer.initRTO"));
    }

    /**
     * <p>The RTT row names the floor once. The old form printed it twice - "RTT floor"
     * in the clause and the number as a second value - and left the ask unlabeled.
     */
    @Test
    public void floorRowNamesTheFloorOnce() {
        String row = Tuner.BaseParam.rttFloorRow("i2p.streaming.initialResendDelay", 900, 3000);
        assertTrue(row, row.startsWith("Raised i2p.streaming.initialResendDelay " +
                                      "from 900 to 3000 -> "));
        assertTrue("the cause follows the arrow: " + row,
                   row.contains("The measured RTT floor"));
        assertTrue("the floor is stated once: " + row, row.indexOf("3000") == row.lastIndexOf("3000"));
    }

    /**
     * <p>Neither row wraps or runs past the log page for the longest paired parameter
     * name the Tuner carries and the widest values its paired members take - five
     * digits, the ceiling of the retransmit and test-period ranges they are clamped
     * against.
     */
    @Test
    public void bothRowsFitTheLogPage() {
        String pair = Tuner.BaseParam.pairClampRow(LONG_NAME, 99999, 99999, 99999);
        String floor = Tuner.BaseParam.rttFloorRow(LONG_NAME, 99999, 99999);
        for (String row : new String[] {pair, floor}) {
            assertFalse(row, row.contains("\n"));
            assertTrue(row.length() + " chars: " + row, row.length() <= 100);
        }
    }
}
