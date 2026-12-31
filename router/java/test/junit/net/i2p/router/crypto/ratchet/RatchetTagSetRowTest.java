package net.i2p.router.crypto.ratchet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The rows the ratchet writes about a tag set, and the one-line form of a tag set they name
 * it by.
 * <p>A tag set used to be dumped in full under the finding: six lines, and two more for every tag
 * in the set, on a path a peer triggers by sending a tag it should not send. The out-of-window row
 * alone cost between six and seventy lines per burst, and the teardown row for a drained set cost
 * six.
 *
 * @since 0.9.72+
 */
public class RatchetTagSetRowTest {

    /**
     * <p>A fixture group for the tag set rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public RatchetTagSetRowTest() {}

    /**
     * <p>A set is named by which set it is and the tag numbers it will take - the window is the
     * whole point of a row about a tag that fell outside it.
     */
    @Test
    public void theSummaryNamesTheWindowItFailed() {
        assertEquals("Set: 3 * Window: 5-44", RatchetTagSet.summary(3, 5, 44));
        assertEquals("Set: 12 * Window: 0-65535", RatchetTagSet.summary(12, 0, 65535));
    }

    /**
     * <p>A set with no tags says so in words. A window of {@code -1--1} is not a measurement, and
     * a row that prints one asks the reader to work out what was empty.
     */
    @Test
    public void anEmptySetSaysSoInWords() {
        assertEquals("Set: 0 * Tags: none", RatchetTagSet.summary(0, -1, -1));
        assertFalse(RatchetTagSet.summary(0, -1, -1).contains("-1"));
    }

    /**
     * <p>The out-of-window row keeps the tag and the window on one line, even for the widest set
     * the ratchet can reach - the row is written once per stray tag and the peer chooses how many
     * it sends.
     */
    @Test
    public void theOutsideWindowRowHoldsOneLineAtTheWidestWindow() {
        String row = RatchetSKM.tagOutsideWindowRow("abcd1234", RatchetTagSet.summary(3, 5, 44));
        assertEquals("Consuming a tag -> Outside the tag set's window * Tag: abcd1234" +
                     " * Set: 3 * Window: 5-44", row);
        // Five digits of set id and a window at the top of the tag space: the longest the row can
        // ever be.
        String widest = RatchetSKM.tagOutsideWindowRow("abcd1234",
                                                       RatchetTagSet.summary(65535, 64535, 65535));
        for (String each : new String[] {row, widest}) {
            assertEquals(each, 1, each.split("\n").length);
            assertTrue(each + " is " + each.length() + " chars", each.length() <= 100);
        }
    }

    /**
     * <p>The teardown row for a drained set says what happened and names the set, on the line the
     * finding is already on.
     */
    @Test
    public void theTeardownRowSaysWhatWasConsumed() {
        String row = RatchetSKM.emptyTagSetRow(RatchetTagSet.summary(3, -1, -1));
        assertEquals("Removing an empty tag set -> All tags consumed * Set: 3 * Tags: none", row);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.length() <= 100);
    }

    /**
     * <p>Neither row puts a non-hash in brackets or leaves a value unlabelled: the tag prefix is
     * unbracketed because eight base64 characters are the shape the log page parses as a
     * destination, and every measurement here carries a key.
     */
    @Test
    public void noRowBracketsAValueThatIsNotAHash() {
        String row = RatchetSKM.tagOutsideWindowRow("abcd1234", RatchetTagSet.summary(3, 5, 44));
        assertFalse(row, row.contains("["));
        assertFalse(row, row.contains("("));
        assertTrue(row, row.contains("Tag: abcd1234"));
        assertTrue(row, row.contains("Window: 5-44"));
    }
}
