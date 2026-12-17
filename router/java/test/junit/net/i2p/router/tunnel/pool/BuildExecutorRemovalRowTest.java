package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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

    /** <p>Runs the removal rows; it holds no state. */
    public BuildExecutorRemovalRowTest() {}

    /** <p>An age well past the 5-20s deadline builds are expired at. */
    private static final long LATE_AGE_MS = 22 * 1000L;

    /** <p>An age inside the deadline. */
    private static final long ON_TIME_AGE_MS = 2 * 1000L;

    /**
     * <p>What the row names the build as - the short form of the tunnel config,
     * role and class, nickname and 8-character destination, which is what
     * {@link net.i2p.router.tunnel.TunnelCreatorConfig#toShortString()} returns for
     * a client tunnel with a nickname. A nickname at the 32-character cap makes the
     * two DEBUG rows that also carry the map count run a little over the limit, and
     * the tunnel name is one indivisible value, so it is the row that goes over, not
     * the value that gets wrapped.
     */
    private static final String TUNNEL = "Outbound Client tunnel I2P IRC [abcdefgh]";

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
        assertTrue(endpoint, endpoint.contains("reached"));
        assertTrue(cancel, cancel.contains("Cancelled"));
    }

    /**
     * <p>Every reason that writes a row on time is named by its own words, and the
     * reply row keeps the wording the map diagnostic is grepped with.
     */
    @Test
    public void testEveryOnTimePathHasItsOwnRow() {
        assertTrue(BuildExecutor.removalLabel(RemovalReason.REPLY, false)
                   .startsWith("Build reply received"));
        assertTrue(BuildExecutor.removalLabel(RemovalReason.CANCELLED, true)
                   .contains("after its deadline"));
        assertTrue(BuildExecutor.removalLabel(RemovalReason.ENDPOINT_REQUEST, true)
                   .contains("arrived late"));
        assertTrue(BuildExecutor.removalLabel(RemovalReason.COMPLETED, true)
                   .contains("finished after its deadline"));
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
        assertTrue(row, row.contains("Cancelled after its deadline"));
    }

    /**
     * <p>The map pressure rides only on the routine rows: a late removal is about
     * one build, and the count of what is still outstanding belongs to the rows
     * that are read as a sample of the map.
     */
    @Test
    public void testOnlyRoutineRowsReportTheMap() {
        assertTrue(BuildExecutor.removalRow(RemovalReason.REPLY, false, ON_TIME_AGE_MS, 7, config())
                   .contains(" * Builds in flight: 7"));
        String routine = BuildExecutor.removalRow(RemovalReason.CANCELLED, false,
                                                  ON_TIME_AGE_MS, 7, config());
        assertTrue(routine, routine.contains(" * Builds in flight: 7"));
        assertFalse(BuildExecutor.removalRow(RemovalReason.REPLY, true, LATE_AGE_MS, 7, config())
                    .contains("in flight"));
    }

    /**
     * <p>Layout: one row is one line. The tunnel the build was for is the outcome
     * the arrow points at, not a second line, and the whole row stays inside the
     * house limit for a tunnel name of the longest form the log can produce.
     */
    @Test
    public void testRowsStayOnOneLineAndInsideTheLimit() {
        for (RemovalReason reason : RemovalReason.values()) {
            for (boolean late : new boolean[] {true, false}) {
                String row = BuildExecutor.removalRow(reason, late, LATE_AGE_MS, 12, config());
                if (row == null) {
                    continue;
                }
                String name = reason + " / late=" + late;
                assertFalse(name + " wraps: " + row, row.contains("\n"));
                assertTrue(name + " names no tunnel: " + row, row.contains(TUNNEL));
                assertTrue(name + " has no arrow: " + row, row.contains(" -> "));
                // The tunnel name is the only part of the row whose length is not
                // ours to hold down, so the budget is stated beside it: a nickname
                // at the 32-character cap may push the line over 100, and the house
                // allows that for one indivisible value rather than wrapping it.
                int fixed = row.length() - TUNNEL.length();
                assertTrue(name + " carries " + fixed + " chars beside the name", fixed <= 60);
                assertTrue(name + " is " + row.length() + " chars: " + row, row.length() <= 100);
            }
        }
    }

    /**
     * <p>The label is the event and the tunnel is the outcome, so the row never
     * spends a clause restating its own label - "Late build reply -> Reply arrived
     * after its deadline" named the same event twice and pushed the tunnel onto a
     * continuation line.
     */
    @Test
    public void testNoRowRestatesItsOwnLabel() {
        String late = BuildExecutor.removalRow(RemovalReason.REPLY, true, LATE_AGE_MS, 4, config());
        assertTrue(late, late.startsWith("Late build reply -> " + TUNNEL));
        String label = BuildExecutor.removalLabel(RemovalReason.REPLY, true);
        String rest = late.substring(label.length());
        assertFalse(late, rest.toLowerCase().contains("reply"));
        assertFalse(late, rest.toLowerCase().contains("deadline"));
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
     * <p>A config used only for the text the row names it with.
     *
     * @return a mock config carrying {@link #TUNNEL}, never null
     */
    private static PooledTunnelCreatorConfig config() {
        PooledTunnelCreatorConfig cfg = mock(PooledTunnelCreatorConfig.class);
        when(cfg.toShortString()).thenReturn(TUNNEL);
        return cfg;
    }
}
