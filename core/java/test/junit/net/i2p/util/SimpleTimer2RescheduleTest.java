package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>What the timer says when it puts a recurring event back on the schedule.
 *
 * <p>"Rescheduling after run: RetransmitEvent" ran at info once per run of every
 * recurring timer - 2,700 records in an 18-minute ring - and named neither the
 * delay it was rescheduled for nor that this is ordinary bookkeeping. When a
 * periodic job stops running, the delay is the one number worth having.
 *
 * @since 0.9.72+
 */
public class SimpleTimer2RescheduleTest {

    /**
     * <p>Runs the cases. The helper under test is static and holds nothing beyond
     * the event's name.
     */
    public SimpleTimer2RescheduleTest() {
    }

    /** <p>A recurring event, named so the line has something to print. */
    private static class RetransmitEvent extends SimpleTimer2.TimedEvent {
        @Override
        public void timeReached() {
        }
    }

    /**
     * <p>The line names the event by its class and carries the delay with its unit.
     */
    @Test
    public void theLineNamesTheEventAndTheDelay() {
        String line = SimpleTimer2.TimedEvent.rescheduleLine(new RetransmitEvent(), 15 * 1000L);
        assertEquals("Rescheduling the timer after its run -> Next run in 15s * Timer: RetransmitEvent",
                     line);
    }

    /**
     * <p>A sub-second delay is written in milliseconds, not rounded to zero seconds.
     */
    @Test
    public void aShortDelayIsNotRoundedAway() {
        String line = SimpleTimer2.TimedEvent.rescheduleLine(new RetransmitEvent(), 500L);
        assertTrue(line, line.contains("Next run in 500ms"));
        assertFalse(line, line.contains("Next run in 0"));
    }

    /**
     * <p>An event whose next run time has already passed is reported as overdue -
     * "Next run in -45s" is a duration that means the opposite of what it says.
     */
    @Test
    public void anOverdueRunSaysSo() {
        String line = SimpleTimer2.TimedEvent.rescheduleLine(new RetransmitEvent(), -45 * 1000L);
        assertTrue(line, line.contains("Next run is overdue by 45s"));
        assertFalse(line, line.contains("in -"));
    }

    /**
     * <p>The line is not the bare gerund it used to be: the arrow points at what
     * the router is doing about the event.
     */
    @Test
    public void theLineSaysWhatItIsDoing() {
        String line = SimpleTimer2.TimedEvent.rescheduleLine(new RetransmitEvent(), 0L);
        assertFalse(line, line.contains("Rescheduling after run:"));
        assertTrue(line, line.startsWith("Rescheduling the timer after its run ->"));
        assertTrue(line, line.endsWith("* Timer: RetransmitEvent"));
    }
}
