package net.i2p.i2ptunnel;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests the three pure helpers behind the async body stall policy:
 * {@link I2PTunnelHTTPServer#computeStallWindowMs},
 * {@link I2PTunnelHTTPServer#stallWindowMs} and
 * {@link I2PTunnelHTTPServer#classifyStalledSide}.
 *
 * <p>Background: a 45MB download stalled after 3.2MB and was logged as "local
 * backend silent" while the same backend served the whole file in 4ms on a
 * fresh connection, and the window was a flat 5s whatever had already
 * transferred. Once the stalled side was named correctly, every kill a live
 * router logged turned out to be a body parked writing to the destination, cut
 * at the 60s floor while its stream was still alive. All three defects are
 * pinned here.
 *
 * @since 0.9.71+
 */
public class StallPolicyTest {

    /**
     * <p>Runs the cases. Both helpers under test are static and hold nothing, so no
     * tunnel or socket is needed.
     */
    public StallPolicyTest() {
    }

    /** <p>The stall window a body earns before it has moved anything, ms. */
    private static final long BASE = I2PTunnelHTTPServer.STALL_WINDOW_FLOOR_MS;

    // ---- computeStallWindowMs ----

    /**
     * <p>The floor is the window a small body gets, and the number the whole scaling
     * table is built from.
     */
    @Test
    public void floorIsSixtySeconds() {
        assertEquals(60_000L, I2PTunnelHTTPServer.STALL_WINDOW_FLOOR_MS);
    }

    /**
     * <p>A body under a megabyte keeps the base window: it has not demonstrably
     * earned patience it has not used.
     */
    @Test
    public void smallBodyUsesBaseWindow() {
        assertEquals(BASE, I2PTunnelHTTPServer.computeStallWindowMs(BASE, 0));
        assertEquals(BASE, I2PTunnelHTTPServer.computeStallWindowMs(BASE, 9_000));
        assertEquals(BASE, I2PTunnelHTTPServer.computeStallWindowMs(BASE, 1_048_575));
    }

    /**
     * <p>The first megabyte doubles the window - the tier boundary is inclusive, so
     * the byte that reaches it earns the step.
     */
    @Test
    public void oneMegabyteDoublesTheWindow() {
        assertEquals(BASE * 2, I2PTunnelHTTPServer.computeStallWindowMs(BASE, 1_048_576));
    }

    /**
     * <p>Eight megabytes quadruples it: the tiers multiply, they do not add.
     */
    @Test
    public void eightMegabytesQuadruplesTheWindow() {
        assertEquals(BASE * 4, I2PTunnelHTTPServer.computeStallWindowMs(BASE, 8L * 1024 * 1024));
    }

    /**
     * <p>Thirty-two megabytes is eight times the base, the last tier in the table.
     */
    @Test
    public void thirtyTwoMegabytesIsEightTimes() {
        assertEquals(BASE * 8, I2PTunnelHTTPServer.computeStallWindowMs(BASE, 32L * 1024 * 1024));
    }

    /**
     * <p>The installer that kept failing (45,447,097 bytes) sits in the top tier, so
     * it is served by the eight-times window, not by the cap above it.
     */
    @Test
    public void installerSizeGetsTheFullEightTimes() {
        assertEquals(BASE * 8, I2PTunnelHTTPServer.computeStallWindowMs(BASE, 45_447_097L));
    }

    /**
     * <p>The top tier is 8x the base window; the cap is a ceiling above that, not the
     * value a large body reaches.
     */
    @Test
    public void scalingStopsAtTheTopTier() {
        long huge = 10_000L * 1024 * 1024;
        assertEquals(BASE * 8, I2PTunnelHTTPServer.computeStallWindowMs(BASE, huge));
        assertTrue("the top tier must stay under the hard ceiling",
                   I2PTunnelHTTPServer.computeStallWindowMs(BASE, huge)
                       <= I2PTunnelHTTPServer.MAX_STALL_WINDOW_MS);
    }

    /**
     * <p>A base of zero or less turns stall detection off entirely rather than
     * producing a scaled window, which is how the feature is disabled by config.
     */
    @Test
    public void nonPositiveBaseDisablesStallDetection() {
        assertEquals(0, I2PTunnelHTTPServer.computeStallWindowMs(0, 45_447_097L));
        assertEquals(0, I2PTunnelHTTPServer.computeStallWindowMs(-1, 0));
    }

    /**
     * <p>A bigger body never gets a shorter window: the tiers only ever add patience,
     * across every boundary and past the top of the table.
     */
    @Test
    public void windowIsMonotonicInBytesTransferred() {
        long previous = 0;
        long[] samples = { 0, 1024, 1_048_576, 4_000_000, 8_388_608, 32_000_000, 45_447_097, 1L << 40 };
        for (long bytes : samples) {
            long window = I2PTunnelHTTPServer.computeStallWindowMs(BASE, bytes);
            assertTrue("window shrank at " + bytes + ": " + previous + " -> " + window,
                       window >= previous);
            previous = window;
        }
    }

    // ---- classifyStalledSide ----

    /**
     * <p>With no copy step in flight, a fresher write stamp means the sink kept
     * moving while the source went quiet.
     */
    @Test
    public void fresherWriteMeansSourceWentQuiet() {
        assertEquals(I2PTunnelHTTPServer.STALL_SIDE_SOURCE,
                     I2PTunnelHTTPServer.classifyStalledSide(9_000, 5_000, 3_211_264,
                                                             I2PTunnelHTTPServer.STALL_PHASE_IDLE));
    }

    /**
     * <p>With no copy step in flight, a fresher read stamp means the source kept
     * delivering while the destination backed up.
     */
    @Test
    public void fresherReadMeansEgressBackedUp() {
        assertEquals(I2PTunnelHTTPServer.STALL_SIDE_DESTINATION,
                     I2PTunnelHTTPServer.classifyStalledSide(5_000, 9_000, 3_211_264,
                                                             I2PTunnelHTTPServer.STALL_PHASE_IDLE));
    }

    /**
     * <p>The observation every stall row on a live router carried: both stamps equally
     * stale, because both advance inside one copy step. With no in-flight step to
     * settle it, the classifier must not claim the local backend is dead.
     */
    @Test
    public void equallyStaleWithProgressIsIndeterminate() {
        assertEquals(I2PTunnelHTTPServer.STALL_SIDE_INDETERMINATE,
                     I2PTunnelHTTPServer.classifyStalledSide(7_465, 7_465, 3_211_264,
                                                             I2PTunnelHTTPServer.STALL_PHASE_IDLE));
    }

    /**
     * <p>Equal stamps before any progress mean the first read never returned, so the
     * source is the silent side.
     */
    @Test
    public void equallyStaleBeforeAnyProgressMeansSourceSilent() {
        assertEquals(I2PTunnelHTTPServer.STALL_SIDE_SOURCE,
                     I2PTunnelHTTPServer.classifyStalledSide(5_000, 5_000, 0,
                                                             I2PTunnelHTTPServer.STALL_PHASE_IDLE));
    }

    /**
     * <p>A post-progress tie with no in-flight step cannot prove which side blocked.
     */
    @Test
    public void equallyStaleAfterAnyProgressIsIndeterminate() {
        assertEquals(I2PTunnelHTTPServer.STALL_SIDE_INDETERMINATE,
                     I2PTunnelHTTPServer.classifyStalledSide(5_000, 5_000, 1,
                                                             I2PTunnelHTTPServer.STALL_PHASE_IDLE));
        assertEquals(I2PTunnelHTTPServer.STALL_SIDE_INDETERMINATE,
                     I2PTunnelHTTPServer.classifyStalledSide(5_000, 5_000, 1_024,
                                                             I2PTunnelHTTPServer.STALL_PHASE_IDLE));
    }

    /**
     * <p>The parked call decides the case the stamps cannot. A thread sitting in the
     * read from the local backend for the whole window is a silent source, whatever
     * the two equally-stale stamps look like.
     */
    @Test
    public void parkedInTheReadMeansTheSourceWentSilent() {
        assertEquals(I2PTunnelHTTPServer.STALL_SIDE_SOURCE,
                     I2PTunnelHTTPServer.classifyStalledSide(62_198, 62_198, 786_432,
                                                             I2PTunnelHTTPServer.STALL_PHASE_READ));
    }

    /**
     * <p>A thread sitting in the write or flush to the I2P side is a congested
     * destination - the case a 45MB download was misreported as, sending every
     * diagnosis to the local backend while the backend answered in 4ms.
     */
    @Test
    public void parkedInTheWriteMeansTheDestinationBackedUp() {
        assertEquals(I2PTunnelHTTPServer.STALL_SIDE_DESTINATION,
                     I2PTunnelHTTPServer.classifyStalledSide(62_198, 62_198, 786_432,
                                                             I2PTunnelHTTPServer.STALL_PHASE_WRITE));
    }

    /**
     * <p>The parked call outranks the stamps. A write that has just returned leaves a
     * fresher write stamp while the thread is already back in the read; the read is
     * where the transfer is stuck, and that is what gets reported.
     */
    @Test
    public void theParkedCallBeatsAContradictingStampPair() {
        assertEquals(I2PTunnelHTTPServer.STALL_SIDE_SOURCE,
                     I2PTunnelHTTPServer.classifyStalledSide(5_000, 9_000, 3_211_264,
                                                             I2PTunnelHTTPServer.STALL_PHASE_READ));
        assertEquals(I2PTunnelHTTPServer.STALL_SIDE_DESTINATION,
                     I2PTunnelHTTPServer.classifyStalledSide(9_000, 5_000, 3_211_264,
                                                             I2PTunnelHTTPServer.STALL_PHASE_WRITE));
    }

    /**
     * <p>Every phase reaches a verdict, so the row never reads "on the null".
     */
    @Test
    public void classificationNeverReturnsNull() {
        long[] ages = { 0, 1, 5_000, Long.MAX_VALUE / 4 };
        int[] phases = { I2PTunnelHTTPServer.STALL_PHASE_IDLE, I2PTunnelHTTPServer.STALL_PHASE_READ,
                         I2PTunnelHTTPServer.STALL_PHASE_WRITE };
        for (long read : ages) {
            for (long write : ages) {
                for (long bytes : new long[] { 0, 1_024, 1L << 30 }) {
                    for (int phase : phases) {
                        String side =
                            I2PTunnelHTTPServer.classifyStalledSide(read, write, bytes, phase);
                        assertNotNull(side);
                    }
                }
            }
        }
    }

    /**
     * <p>The phase is printed in the row in prose a reader understands at 3am, and an
     * unrecognised phase is reported as the idle case rather than a bare int.
     */
    @Test
    public void thePhaseIsPrintedInProse() {
        assertEquals("reading from the source",
                     I2PTunnelHTTPServer.describeStallPhase(I2PTunnelHTTPServer.STALL_PHASE_READ));
        assertEquals("writing to the destination",
                     I2PTunnelHTTPServer.describeStallPhase(I2PTunnelHTTPServer.STALL_PHASE_WRITE));
        assertEquals("between copy steps",
                     I2PTunnelHTTPServer.describeStallPhase(I2PTunnelHTTPServer.STALL_PHASE_IDLE));
        assertEquals("between copy steps", I2PTunnelHTTPServer.describeStallPhase(17));
    }

    // ---- stallWindowMs ----

    /**
     * <p>A body parked writing to the I2P destination is rate-limited, not dead, so
     * it is not cut at the configured window. This is the exact case every kill on a
     * live router was: 400,862 bytes moved, then 64,903ms parked in the write, at
     * which point the transfer was closed and the client had to resume.
     */
    @Test
    public void aBodyBlockedOnTheDestinationIsNotCutAtTheConfiguredWindow() {
        long window = I2PTunnelHTTPServer.stallWindowMs(BASE, 400_862L,
                                                       I2PTunnelHTTPServer.STALL_PHASE_WRITE);
        assertEquals(I2PTunnelHTTPServer.DEST_STALL_WINDOW_MS, window);
        assertTrue("the 64.9s stall that killed this transfer must now survive it",
                   window > 64_903L);
    }

    /**
     * <p>A body parked reading from the local backend keeps the configured window:
     * a silent backend is a hung backend, and the handler thread behind it is pinned.
     */
    @Test
    public void aBodyBlockedOnTheSourceKeepsTheConfiguredWindow() {
        assertEquals(BASE, I2PTunnelHTTPServer.stallWindowMs(BASE, 400_862L,
                                                            I2PTunnelHTTPServer.STALL_PHASE_READ));
    }

    /**
     * <p>Between copy steps there is no in-flight call to attribute the stall to, so
     * the configured window stands.
     */
    @Test
    public void anIdleCopyStepKeepsTheConfiguredWindow() {
        assertEquals(BASE, I2PTunnelHTTPServer.stallWindowMs(BASE, 400_862L,
                                                            I2PTunnelHTTPServer.STALL_PHASE_IDLE));
        assertEquals(I2PTunnelHTTPServer.stallWindowMs(BASE, 400_862L,
                                                       I2PTunnelHTTPServer.STALL_PHASE_IDLE),
                     I2PTunnelHTTPServer.stallWindowMs(BASE, 400_862L, 99));
    }

    /**
     * <p>The destination floor never shrinks a window the body already earned by
     * progress: a 32MB body at the 60s base scales to 480s, well past the 300s floor.
     */
    @Test
    public void theFloorNeverShortensAnEarnedWindow() {
        long earned = I2PTunnelHTTPServer.stallWindowMs(BASE, 32L * 1024 * 1024,
                                                       I2PTunnelHTTPServer.STALL_PHASE_WRITE);
        assertEquals(BASE * 8, earned);
        assertTrue(earned > I2PTunnelHTTPServer.DEST_STALL_WINDOW_MS);
    }

    /**
     * <p>A base of zero is the sentinel for stall detection being off, and the floor
     * must not turn it back into a live window.
     */
    @Test
    public void aDisabledWindowStaysDisabledForEveryPhase() {
        assertEquals(0, I2PTunnelHTTPServer.stallWindowMs(0, 45_447_097L,
                                                          I2PTunnelHTTPServer.STALL_PHASE_WRITE));
        assertEquals(0, I2PTunnelHTTPServer.stallWindowMs(-1, 0,
                                                          I2PTunnelHTTPServer.STALL_PHASE_READ));
    }

    /**
     * <p>The destination window is never shorter than the window for any other phase,
     * across every progress tier - the whole point of the split.
     */
    @Test
    public void theDestinationWindowIsNeverTheShortest() {
        long[] bytes = { 0, 1024, 1_048_576, 8L * 1024 * 1024, 32L * 1024 * 1024, 1L << 40 };
        for (long b : bytes) {
            long dest = I2PTunnelHTTPServer.stallWindowMs(BASE, b,
                                                          I2PTunnelHTTPServer.STALL_PHASE_WRITE);
            long src = I2PTunnelHTTPServer.stallWindowMs(BASE, b,
                                                         I2PTunnelHTTPServer.STALL_PHASE_READ);
            long idle = I2PTunnelHTTPServer.stallWindowMs(BASE, b,
                                                          I2PTunnelHTTPServer.STALL_PHASE_IDLE);
            assertTrue("dest window shrank at " + b, dest >= src);
            assertTrue("dest window shrank at " + b, dest >= idle);
            assertTrue("the window must stay bounded",
                       dest <= I2PTunnelHTTPServer.MAX_STALL_WINDOW_MS);
        }
    }

    /**
     * <p>The floor is the streaming layer's own inactivity window, not a second
     * number invented here: the stream, not this server, decides that a peer is dead.
     */
    @Test
    public void theFloorMatchesTheStreamingInactivityWindow() {
        assertEquals(300_000L, I2PTunnelHTTPServer.DEST_STALL_WINDOW_MS);
    }
}
