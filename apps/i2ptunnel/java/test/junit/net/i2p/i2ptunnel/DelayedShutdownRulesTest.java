package net.i2p.i2ptunnel;

import static org.junit.Assert.*;

import org.junit.Test;

import net.i2p.util.RandomSource;

/**
 * <p>Pins the two rules that decide how long a graceful restart defers, and for
 * which servers.
 *
 * <p>The console's restart button renders its countdown from
 * {@link TunnelControllerGroup#getRemainingShutdownDelay()}, which is the
 * longest configured shutdown delay minus the time elapsed. Both ends of that
 * number come from the rules here: which servers count as delayed at all, and
 * how long the group is willing to wait for them. A server that is wrongly
 * counted defers a restart for a tunnel that stops at once; a wait bound that is
 * too small stops measuring the deferral before the servers have stopped, and
 * the countdown the user is watching lies.
 *
 * <p>The wait bound also has to stay finite. It applies to the shutdown path that has
 * to finish - the one already inside a shutdown - where a misconfigured delay of hours
 * must not stall a router that is trying to restart. The graceful path has no such
 * bound: it holds the shutdown open until every server has stopped, which is the whole
 * point of the delay.
 */
public class DelayedShutdownRulesTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for
     * each one; the rules under test are static and carry no state.
     */
    public DelayedShutdownRulesTest() {}

    // ---------- which servers defer the shutdown ----------

    /**
     * <p>A server with a range to pick from stops on a timer, so the shutdown
     * defers for it.
     */
    @Test
    public void testServerWithADelayRangeIsDelayed() {
        assertTrue(TunnelControllerGroup.isDelayedServer(0, 60));
        assertTrue(TunnelControllerGroup.isDelayedServer(30, 31));
        assertTrue(TunnelControllerGroup.isDelayedServer(0, Integer.MAX_VALUE));
    }

    /**
     * <p>A server with no range stops at once, so it is not part of the delayed
     * shutdown and the router does not defer for it.
     */
    @Test
    public void testServerWithoutARangeIsNotDelayed() {
        assertFalse("an empty range stops immediately", TunnelControllerGroup.isDelayedServer(0, 0));
        assertFalse("an inverted range is not a range", TunnelControllerGroup.isDelayedServer(60, 30));
        assertFalse("equal bounds stop immediately", TunnelControllerGroup.isDelayedServer(45, 45));
    }

    /**
     * <p>A server with no delay configured reports negative bounds, and is not
     * part of the delayed shutdown.
     */
    @Test
    public void testServerWithNoDelayConfiguredIsNotDelayed() {
        assertFalse(TunnelControllerGroup.isDelayedServer(-1, -1));
        assertFalse("a minimum of -1 means unset", TunnelControllerGroup.isDelayedServer(-1, 120));
    }

    // ---------- how long the group waits ----------

    /** <p>The floor is a 30 second margin, so a zero delay is not a zero wait. */
    @Test
    public void testWaitHasAMargin() {
        assertEquals(30 * 1000L, TunnelControllerGroup.maxWaitMs(0));
        assertEquals(31 * 1000L, TunnelControllerGroup.maxWaitMs(1));
    }

    /**
     * <p>A delay inside the cap is honoured in full, plus the margin: the servers
     * get the time the user configured for them.
     */
    @Test
    public void testWaitHonoursADelayInsideTheCap() {
        assertEquals(90 * 1000L, TunnelControllerGroup.maxWaitMs(60));
        assertEquals(299 * 1000L, TunnelControllerGroup.maxWaitMs(269));
        assertEquals(300 * 1000L, TunnelControllerGroup.maxWaitMs(270));
    }

    /**
     * <p>The cap is five minutes. It bounds the wait for a shutdown sequence that
     * has to finish, so a delay of hours cannot stall a restart.
     */
    @Test
    public void testWaitIsCapped() {
        assertEquals(300 * 1000L, TunnelControllerGroup.maxWaitMs(271));
        assertEquals(300 * 1000L, TunnelControllerGroup.maxWaitMs(3600));
        assertEquals(300 * 1000L, TunnelControllerGroup.maxWaitMs(Integer.MAX_VALUE));
    }

    /** <p>The wait is never negative, whatever the delay is. */
    @Test
    public void testWaitIsNeverNegative() {
        assertTrue(TunnelControllerGroup.maxWaitMs(0) > 0);
        assertEquals(0L, TunnelControllerGroup.maxWaitMs(-30));
        assertEquals(0L, TunnelControllerGroup.maxWaitMs(Integer.MIN_VALUE));
    }

    // ---------- what delay one server actually draws ----------

    /**
     * <p>A draw lands inside the configured range: at least the minimum, below the
     * maximum. A draw outside it either stops a site too early for the operator's
     * configuration or holds the router open longer than they allowed for.
     */
    @Test
    public void testADrawStaysInsideTheConfiguredRange() {
        RandomSource rnd = RandomSource.getInstance();
        for (int i = 0; i < 500; i++) {
            int drawn = TunnelControllerGroup.drawnShutdownDelay(90, 600, rnd);
            assertTrue("draw " + drawn + " is below the minimum", drawn >= 90);
            assertTrue("draw " + drawn + " is at or above the maximum", drawn < 600);
        }
    }

    /** <p>A range one second wide has exactly one thing it can draw. */
    @Test
    public void testANarrowRangeDrawsItsMinimum() {
        assertEquals(45, TunnelControllerGroup.drawnShutdownDelay(45, 46,
                                                                  RandomSource.getInstance()));
    }

    /**
     * <p>A zero minimum is a legitimate draw. The range exists so the offline time is
     * not a fixed offset of the restart, so a server configured to stop somewhere in
     * the next minute may stop at once.
     */
    @Test
    public void testAZeroMinimumIsAValidDraw() {
        RandomSource rnd = RandomSource.getInstance();
        boolean sawZero = false;
        for (int i = 0; i < 2000; i++) {
            int drawn = TunnelControllerGroup.drawnShutdownDelay(0, 60, rnd);
            assertTrue(drawn >= 0 && drawn < 60);
            if (drawn == 0) {sawZero = true;}
        }
        assertTrue("a 0-60 range should reach 0 eventually", sawZero);
    }

    /**
     * <p>No range means no wait: the server stops as part of the shutdown itself, and
     * the router does not hold the shutdown open for it.
     */
    @Test
    public void testNoRangeDrawsNoDelay() {
        RandomSource rnd = RandomSource.getInstance();
        assertEquals(0, TunnelControllerGroup.drawnShutdownDelay(0, 0, rnd));
        assertEquals(0, TunnelControllerGroup.drawnShutdownDelay(45, 45, rnd));
        assertEquals(0, TunnelControllerGroup.drawnShutdownDelay(60, 30, rnd));
        assertEquals(0, TunnelControllerGroup.drawnShutdownDelay(-1, -1, rnd));
    }

    // ---------- what the operator is told about the schedule ----------

    /** <p>A live deferral: four servers, draws as they were drawn on a running router. */
    private static final int MEASURED_HARRY = 70;
    private static final int MEASURED_RETRO = 112;
    private static final int MEASURED_WALL = 296;
    private static final int MEASURED_UPDATE = 342;

    /**
     * <p>The per-tunnel line says when the server stops. It does not call that a
     * delayed shutdown: the server is the thing that goes away first, and the router's
     * shutdown is what waits for it - the mirror of the startup line, where "delaying"
     * is honest because the router stays up.
     */
    @Test
    public void theScheduledStopLineSaysWhenTheServerStops() {
        String line = TunnelControllerGroup.delayedStopConsoleLine("harry.i2p", MEASURED_HARRY);
        assertEquals("‣ Stopping harry.i2p in 70s", line);
        assertFalse("not a delay: " + line, line.contains("Delaying"));
        assertFalse("no ellipsis: " + line, line.contains("...") || line.contains("…"));
    }

    /**
     * <p>The router-level row carries both clocks. Measured on a live router on
     * 2026-12-24, a deferral announced "Stopping harry.i2p in 70s" and then ran the
     * router for another 272s before its shutdown began at all; an operator watching
     * the restart button had no way to know the restart was 342s away.
     */
    @Test
    public void theDeferralLineCarriesBothClocks() {
        String line = TunnelControllerGroup.deferralLine("harry.i2p", MEASURED_HARRY,
                                                        MEASURED_UPDATE);
        assertTrue(line, line.contains("Deferring router shutdown -> Stopping harry.i2p in 70s"));
        assertTrue(line, line.contains("Restart begins in 342s"));
        assertEquals("one arrow: " + line, 1, line.split("->").length - 1);
    }

    /**
     * <p>No definite article in the subject: the row names an event, not a thing the
     * reader and the router both already know about.
     */
    @Test
    public void theDeferralLineCarriesNoDefiniteArticle() {
        String line = TunnelControllerGroup.deferralLine("wall.i2p", MEASURED_WALL,
                                                        MEASURED_UPDATE);
        assertFalse("no article: " + line, line.contains(" the "));
        assertTrue(line, line.startsWith("Deferring router shutdown ->"));
    }

    /**
     * <p>Every row of one deferral states the same restart figure, so the plan reads
     * the same from any of them - the longest draw decides, whichever server it
     * belongs to.
     */
    @Test
    public void everyRowOfADeferralStatesTheSameRestartTime() {
        int[] draws = new int[] {MEASURED_HARRY, MEASURED_RETRO, MEASURED_WALL, MEASURED_UPDATE};
        int longest = 0;
        for (int draw : draws) {
            longest = Math.max(longest, draw);
        }
        for (int draw : draws) {
            String line = TunnelControllerGroup.deferralLine("srv", draw, longest);
            assertTrue(line, line.contains("Restart begins in " + longest + "s"));
            assertTrue(line, line.contains(" in " + draw + "s * Restart begins"));
        }
    }

    /**
     * <p>The stop row carries the delay that was honoured, so it can be matched to the
     * row written when the deferral began - the old row said a delay was honoured
     * without saying which, and a deferral of four servers wrote four identical rows.
     */
    @Test
    public void theStoppedLineCarriesTheDelayItHonoured() {
        String line = TunnelControllerGroup.serverStoppedLine("update.skank", MEASURED_UPDATE);
        assertEquals("Stopped server tunnel update.skank -> Scheduled delay honoured (342s)",
                     line);
        assertEquals("one arrow: " + line, 1, line.split("->").length - 1);
    }

    /**
     * <p>Every line of a deferral stays inside the house width, so the tunnel manager
     * and the log page show a schedule without wrapping a server name across two lines.
     */
    @Test
    public void theDeferralLinesFitOneLine() {
        String name = "update.skank";
        assertTrue(TunnelControllerGroup.delayedStopConsoleLine(name, MEASURED_UPDATE).length() <= 90);
        assertTrue(TunnelControllerGroup.deferralLine(name, MEASURED_UPDATE, MEASURED_UPDATE).length() <= 90);
        assertTrue(TunnelControllerGroup.serverStoppedLine(name, MEASURED_UPDATE).length() <= 90);
        String capped = TunnelControllerGroup.deferralLine(name, 300, 300, 500);
        for (String line : capped.split("\n")) {
            assertTrue("line " + line.length() + ": " + line, line.length() <= 90);
        }
        assertTrue(capped, capped.contains("\n* Capped from 500s by the shutdown wait"));
    }

    // ---------- the schedule never outruns the wait ----------

    /** <p>The wait a shutdown that has to finish offers a 90-600s server. */
    private static final long MEASURED_WAIT_MS = TunnelControllerGroup.maxWaitMs(600);

    /**
     * <p>A draw past the wait is cut to it. The bound on the wait exists so a delay
     * configured in hours cannot stall a shutdown that has to finish; without the clamp
     * it abandons the server instead, and a timer still sleeping at process exit takes
     * the site offline at exit rather than through a stop.
     */
    @Test
    public void aDrawPastTheWaitIsCutToIt() {
        assertEquals(300, TunnelControllerGroup.clampedShutdownDelay(500, MEASURED_WAIT_MS));
        assertEquals(200, TunnelControllerGroup.clampedShutdownDelay(200, MEASURED_WAIT_MS));
        assertEquals(500, TunnelControllerGroup.clampedShutdownDelay(500, Long.MAX_VALUE));
    }

    /**
     * <p>No server of a real configuration is ever scheduled past the wait: across the
     * whole configured range of the live router's most-delayed server, every draw fits.
     */
    @Test
    public void noServerIsScheduledPastTheWait() {
        for (int drawn = 90; drawn <= 600; drawn++) {
            int scheduled = TunnelControllerGroup.clampedShutdownDelay(drawn, MEASURED_WAIT_MS);
            assertTrue("scheduled " + scheduled + " for draw " + drawn,
                       scheduled >= 0 && scheduled * 1000L <= MEASURED_WAIT_MS);
        }
    }

    /**
     * <p>A cut schedule says it was cut, and by what: an operator who configured
     * 90-600s needs to know the router decided on 300s, not the draw.
     */
    @Test
    public void aCappedScheduleSaysItWasCapped() {
        String capped = TunnelControllerGroup.deferralLine("update.skank", 300, 300, 500);
        assertTrue(capped, capped.contains("Stopping update.skank in 300s"));
        assertTrue(capped, capped.contains("Capped from 500s by the shutdown wait"));
        String plain = TunnelControllerGroup.deferralLine("update.skank", 300, 300, 300);
        assertFalse("no cap claim when nothing was capped: " + plain, plain.contains("Capped"));
    }

    /**
     * <p>A zero or negative draw is not a delay, and a zero wait schedules nothing
     * negative - a negative sleep is an {@link IllegalThreadStateException} on the
     * timer's own thread, and the server would never be stopped at all.
     */
    @Test
    public void aZeroWaitSchedulesNothingNegative() {
        assertEquals(0, TunnelControllerGroup.clampedShutdownDelay(0, MEASURED_WAIT_MS));
        assertEquals(0, TunnelControllerGroup.clampedShutdownDelay(-5, MEASURED_WAIT_MS));
        assertEquals(0, TunnelControllerGroup.clampedShutdownDelay(120, 0));
        assertEquals(0, TunnelControllerGroup.clampedShutdownDelay(120, -1));
    }

    // ---------- the console's restart countdown ----------

    /** <p>The top of the range the live router's most-delayed server is configured with. */
    private static final int MEASURED_CONFIGURED_MAX = 600;

    /**
     * <p>The countdown runs on the schedule the router drew, not the configured maximum.
     * Measured on a live router on 2026-12-24: a server configured 90-600s drew 342s, so
     * a countdown from 600 still showed 258s of restart left after the router had already
     * begun leaving.
     */
    @Test
    public void theCountdownRunsOnTheScheduleNotTheConfiguredMaximum() {
        assertEquals(MEASURED_UPDATE,
                     TunnelControllerGroup.remainingShutdownDelay(MEASURED_UPDATE, 0));
        assertTrue("the draw, not the range top",
                   TunnelControllerGroup.remainingShutdownDelay(MEASURED_UPDATE, 0) <
                   TunnelControllerGroup.remainingShutdownDelay(MEASURED_CONFIGURED_MAX, 0));
    }

    /**
     * <p>The countdown ends exactly when the router starts its shutdown, and never goes
     * negative while the page is being redrawn - a negative figure renders as a
     * countdown counting up.
     */
    @Test
    public void theCountdownEndsWhenTheShutdownBegins() {
        assertEquals(70, TunnelControllerGroup.remainingShutdownDelay(MEASURED_UPDATE, 272));
        assertEquals(0, TunnelControllerGroup.remainingShutdownDelay(MEASURED_UPDATE, MEASURED_UPDATE));
        assertEquals(0, TunnelControllerGroup.remainingShutdownDelay(MEASURED_UPDATE, 400));
    }

    /**
     * <p>A schedule cut to fit a shutdown wait counts down the cut figure, so the
     * console does not promise a minute and a half of a deferral the router will not
     * offer.
     */
    @Test
    public void aCappedScheduleCountsDownTheCap() {
        int scheduled = TunnelControllerGroup.clampedShutdownDelay(500, MEASURED_WAIT_MS);
        assertEquals(300, scheduled);
        assertEquals(scheduled, TunnelControllerGroup.remainingShutdownDelay(scheduled, 0));
    }
}
