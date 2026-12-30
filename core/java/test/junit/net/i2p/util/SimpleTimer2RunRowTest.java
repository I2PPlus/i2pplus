package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The four rows a timer run writes about itself: ran early, ran late, ran with no
 * scheduled time, ran long.
 *
 * <p>All four used to be a bare sentence with a raw millisecond int in it - "Slow event
 * (760ms): HashlistRenderer", "Running X 5000ms late", "No future: X" - and none of them
 * said what the router did about it or what the number measured. A duration printed as an
 * int also loses its unit the moment it is over a second: "5000ms" where "5s" reads, and a
 * value built by division would print "0s" under a second.
 *
 * <p>The rows are statics taking their parts as arguments, so no timer, thread or clock
 * is needed to run these cases.
 *
 * @since 0.9.72+
 */
public class SimpleTimer2RunRowTest {

    /** <p>Runs the cases; it holds no state of its own. */
    public SimpleTimer2RunRowTest() {
        super();
    }

    /** <p>An event whose rendered name is fixed, so the expected rows are literal. */
    private static final SimpleTimer2.TimedEvent EVENT = new SimpleTimer2.TimedEvent() {
        @Override
        public void timeReached() {
            // the rows under test never run the event
        }

        @Override
        public String toString() {
            return "HashlistRenderer placeholder";
        }
    };

    /**
     * <p>A run that started before its scheduled time is reported with the event as the
     * subject and the drift as a measurement, not as a number inside the sentence.
     */
    @Test
    public void anEarlyRunNamesTheTimerAndTheDrift() {
        String row = SimpleTimer2.TimedEvent.earlyRow(EVENT, 1500L);
        assertEquals("Timer ran before its scheduled time -> HashlistRenderer placeholder" +
                     " * Early by: 1.5s", row);
    }

    /**
     * <p>A run that started over a second late is the symptom the pool scaler acts on, so
     * the row states the lateness as a duration the reader can compare with the pool's
     * tolerance.
     */
    @Test
    public void aLateRunStatesTheLatenessAsADuration() {
        String row = SimpleTimer2.TimedEvent.lateRow(EVENT, 5000L);
        assertEquals("Timer ran after its scheduled time -> HashlistRenderer placeholder" +
                     " * Late by: 5s", row);
        assertFalse("no raw millisecond int: " + row, row.contains("5000ms"));
    }

    /**
     * <p>An event reaching the worker with no scheduled time is a scheduler race, and the
     * old row - "No future: HashlistRenderer" - read as a comment about the calendar and
     * never said the event still ran.
     */
    @Test
    public void aMissingScheduleSaysTheEventRanAnyway() {
        String row = SimpleTimer2.TimedEvent.noFutureRow(EVENT);
        assertEquals("Timer had no scheduled time -> Running it anyway" +
                     " * Timer: HashlistRenderer placeholder", row);
    }

    /**
     * <p>A long run is only long relative to a budget, and the old row put the duration in
     * parentheses outside the sentence with no threshold beside it. The budget is printed
     * so the reader knows how far past it the run went.
     */
    @Test
    public void aLongRunCarriesItsBudget() {
        String row = SimpleTimer2.TimedEvent.slowRow(EVENT, 760L);
        assertEquals("Timer ran long -> HashlistRenderer placeholder" +
                     " * Run time: 760ms * Budget: 500ms", row);
    }

    /**
     * <p>The budget the row prints is the budget the caller compares against, so the two
     * cannot drift apart and leave a row claiming a run was slow at a threshold nothing
     * enforces.
     */
    @Test
    public void theBudgetInTheRowIsTheOneTheCallerUses() {
        String row = SimpleTimer2.TimedEvent.slowRow(EVENT, SimpleTimer2.TimedEvent.SLOW_RUN_MS + 1);
        assertTrue(row, row.contains("Budget: 500ms"));
    }

    /**
     * <p>Every duration comes from the house formatter, so a sub-second value keeps ms and
     * a longer one moves to seconds - and no row concatenates a unit onto a value that
     * already carries one.
     */
    @Test
    public void theDurationsComeFromTheFormatter() {
        assertTrue(SimpleTimer2.TimedEvent.slowRow(EVENT, 900L).contains("Run time: 900ms"));
        // the formatter keeps seconds up to three minutes, then moves to minutes
        assertTrue(SimpleTimer2.TimedEvent.lateRow(EVENT, 65_000L).contains("Late by: 65s"));
        assertTrue(SimpleTimer2.TimedEvent.lateRow(EVENT, 125_000L).contains("Late by: 125s"));
        assertTrue(SimpleTimer2.TimedEvent.lateRow(EVENT, 185_000L).contains("Late by: 3m"));
        for (String row : new String[] {
                SimpleTimer2.TimedEvent.earlyRow(EVENT, 1500L),
                SimpleTimer2.TimedEvent.lateRow(EVENT, 5000L),
                SimpleTimer2.TimedEvent.slowRow(EVENT, 760L) }) {
            assertFalse("no doubled unit: " + row, row.contains("msms"));
            assertFalse("no zero-second duration: " + row, row.contains(": 0s"));
        }
    }

    /**
     * <p>Every row is the event's finding, so the arrow points at words, and none of them
     * puts a method name or a bare code in the message.
     */
    @Test
    public void everyRowPointsItsArrowAtWords() {
        for (String row : new String[] {
                SimpleTimer2.TimedEvent.earlyRow(EVENT, 1500L),
                SimpleTimer2.TimedEvent.lateRow(EVENT, 5000L),
                SimpleTimer2.TimedEvent.noFutureRow(EVENT),
                SimpleTimer2.TimedEvent.slowRow(EVENT, 760L) }) {
            int arrow = row.indexOf(" -> ");
            assertTrue("an arrow with words after it: " + row,
                       arrow > 0 && arrow + 4 < row.length());
            assertFalse("no bracketed identifier squatting on the hash form: " + row,
                        row.contains("[") || row.contains("]"));
        }
    }
}
