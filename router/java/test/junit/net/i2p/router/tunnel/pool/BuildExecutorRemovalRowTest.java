package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.Test;

import net.i2p.router.tunnel.pool.BuildExecutor.RemovalReason;

/**
 * <p>The row written when a build leaves the building maps has to name the path
 * that removed it.
 *
 * <p>An entry leaves on four paths - a reply arriving, our own inbound request
 * reaching us as the endpoint, the build pass cancelling an excess build, and
 * {@code buildComplete()} clearing a finished build - and the rows used to
 * describe all of them as replies. Anything the expiry scan had claimed first was
 * logged as "Late build reply", and anything removed on time as "Reply received",
 * so a cancelled build, a build that finished after being timed out, and a
 * request that arrived at our own endpoint each wrote a row claiming a reply that
 * never came. Measured live: 68 of those rows in ten minutes against the 13 late
 * replies the reply-latency stat counted, which made the one number the reply
 * budget is sized against unreadable.
 *
 * @since 0.9.72+
 */
public class BuildExecutorRemovalRowTest {

    /** <p>An age well past the 5-20s deadline builds are expired at. */
    private static final long LATE_AGE_MS = 22 * 1000L;

    /** <p>An age inside the deadline. */
    private static final long ON_TIME_AGE_MS = 2 * 1000L;

    /**
     * <p>A build removed on time by the completion path writes no row at all -
     * {@code buildComplete()} has already written that build's own row, and the
     * caller used to write a second one for the same event.
     */
    @Test
    public void testCompletedOnTimeWritesNoRow() {
        assertNull(RemovalReason.COMPLETED.toString(),
                   BuildExecutor.removalRow(RemovalReason.COMPLETED, false,
                                            ON_TIME_AGE_MS, 4, config()));
    }

    /**
     * <p>Only a reply is ever called a late reply. The other three paths remove a
     * build the expiry scan had already given up on, and calling those late replies
     * is the defect: it counts builds that never answered as replies that answered
     * late.
     */
    @Test
    public void testOnlyAReplyIsCalledALateReply() {
        String lateReply = BuildExecutor.removalLabel(RemovalReason.REPLY, true);
        assertTrue(lateReply, lateReply.contains("Late build reply"));
        for (RemovalReason reason : RemovalReason.values()) {
            if (reason == RemovalReason.REPLY) {
                continue;
            }
            String label = BuildExecutor.removalLabel(reason, true);
            assertFalse(reason + " claimed a reply: " + label,
                        label.toLowerCase().contains("reply"));
        }
    }

    /**
     * <p>A removal that was not a reply never says "Reply received" either - the
     * other half of the same defect, at the DEBUG level.
     */
    @Test
    public void testOnTimeRemovalsSayWhatRemovedThem() {
        String cancel = BuildExecutor.removalLabel(RemovalReason.CANCELLED, false);
        assertFalse(cancel, cancel.toLowerCase().contains("reply"));
        String endpoint = BuildExecutor.removalLabel(RemovalReason.ENDPOINT_REQUEST, false);
        assertFalse(endpoint, endpoint.toLowerCase().contains("reply"));
        assertTrue(endpoint, endpoint.contains("endpoint"));
        assertTrue(cancel, cancel.contains("Cancelling"));
    }

    /**
     * <p>Every reason that writes a row on time is named by its own words, and the
     * reply row keeps the wording the map diagnostic is grepped with.
     */
    @Test
    public void testEveryOnTimePathHasItsOwnRow() {
        assertTrue(BuildExecutor.removalLabel(RemovalReason.REPLY, false)
                   .startsWith("Removing from building map -> Reply received"));
        assertTrue(BuildExecutor.removalLabel(RemovalReason.CANCELLED, true)
                   .contains("past its deadline"));
        assertTrue(BuildExecutor.removalLabel(RemovalReason.ENDPOINT_REQUEST, true)
                   .contains("after its deadline"));
        assertTrue(BuildExecutor.removalLabel(RemovalReason.COMPLETED, true)
                   .contains("Finished after its deadline"));
    }

    /**
     * <p>A removal that is not the expected outcome of its own path - anything the
     * expiry scan reached first, and a cancellation - is worth the console; the
     * routine ones stay at DEBUG.
     */
    @Test
    public void testOnlyUnusualRemovalsLogAtInfo() {
        for (RemovalReason reason : RemovalReason.values()) {
            assertTrue(reason + " after its deadline", BuildExecutor.removalIsInfo(reason, true));
        }
        assertTrue(BuildExecutor.removalIsInfo(RemovalReason.CANCELLED, false));
        assertFalse(BuildExecutor.removalIsInfo(RemovalReason.REPLY, false));
        assertFalse(BuildExecutor.removalIsInfo(RemovalReason.ENDPOINT_REQUEST, false));
        assertFalse(BuildExecutor.removalIsInfo(RemovalReason.COMPLETED, false));
    }

    /**
     * <p>A reply is measured as a round trip; the other paths never saw one, so
     * their value is how long the build had been in flight. Printing an RTT for a
     * build that was never answered reports a measurement that does not exist.
     */
    @Test
    public void testOnlyAReplyIsMeasuredAsARoundTrip() {
        String reply = BuildExecutor.removalRow(RemovalReason.REPLY, true,
                                                LATE_AGE_MS, 4, config());
        assertTrue(reply, reply.contains(" * RTT: 22s"));
        assertFalse(reply, reply.contains("Age"));
        for (RemovalReason reason : RemovalReason.values()) {
            if (reason == RemovalReason.REPLY || reason == RemovalReason.COMPLETED) {
                continue;
            }
            String row = BuildExecutor.removalRow(reason, true, LATE_AGE_MS, 4, config());
            assertTrue(reason + ": " + row, row.contains(" * Age: 22s"));
            assertFalse(reason + ": " + row, row.contains("RTT"));
        }
    }

    /**
     * <p>A build that was never dispatched has no creation time to age against, so
     * the row says what happened and carries no duration rather than an age read
     * off the epoch.
     */
    @Test
    public void testAnUndispatchedBuildCarriesNoDuration() {
        String row = BuildExecutor.removalRow(RemovalReason.CANCELLED, true, -1, 4, config());
        assertFalse(row, row.contains("Age"));
        assertTrue(row, row.contains("Cancelling an in-flight build"));
    }

    /**
     * <p>The map pressure rides only on the routine rows: a late removal is about
     * one build, and the count of what is still outstanding belongs to the rows
     * that are read as a sample of the map.
     */
    @Test
    public void testOnlyRoutineRowsReportTheMap() {
        assertTrue(BuildExecutor.removalRow(RemovalReason.REPLY, false, ON_TIME_AGE_MS, 7, config())
                   .contains(" * Builds still in flight: 7"));
        String routine = BuildExecutor.removalRow(RemovalReason.CANCELLED, false,
                                                  ON_TIME_AGE_MS, 7, config());
        assertTrue(routine, routine.contains(" * Builds still in flight: 7"));
        assertFalse(BuildExecutor.removalRow(RemovalReason.REPLY, true, LATE_AGE_MS, 7, config())
                    .contains("in flight"));
    }

    /**
     * <p>Layout: the build itself goes on a continuation line, the first line stays
     * inside the house limit, and every value carries its unit.
     */
    @Test
    public void testRowsWrapTheBuildAndStayShort() {
        for (RemovalReason reason : RemovalReason.values()) {
            for (boolean late : new boolean[] {true, false}) {
                String row = BuildExecutor.removalRow(reason, late, LATE_AGE_MS, 12, config());
                if (row == null) {
                    continue;
                }
                String first = row.substring(0, row.indexOf('\n'));
                assertTrue(reason + " / late=" + late + " first line " + first.length(),
                           first.length() <= 100);
                assertTrue(reason + " / late=" + late, row.contains("\n* Tunnel: "));
                assertFalse(reason + " / late=" + late, row.startsWith("\n"));
                long newlines = row.chars().filter(c -> c == '\n').count();
                assertEquals(reason + " / late=" + late, 1, newlines);
            }
        }
    }

    /**
     * <p>The rows are built from the label and the values, so the two halves cannot
     * drift apart into different wording.
     */
    @Test
    public void testRowStartsWithItsLabel() {
        for (RemovalReason reason : RemovalReason.values()) {
            for (boolean late : new boolean[] {true, false}) {
                String label = BuildExecutor.removalLabel(reason, late);
                String row = BuildExecutor.removalRow(reason, late, ON_TIME_AGE_MS, 3, config());
                if (label == null) {
                    assertNull(reason + " on time", row);
                } else {
                    assertTrue(reason + " / late=" + late, row.startsWith(label));
                }
            }
        }
    }

    /**
     * <p>A config only used for its text, which the row appends.
     *
     * @return a mock config, never null
     */
    private static PooledTunnelCreatorConfig config() {
        return mock(PooledTunnelCreatorConfig.class);
    }
}
