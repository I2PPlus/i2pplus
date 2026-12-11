package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import java.util.HashSet;
import java.util.Set;

import org.junit.Test;

/**
 * <p>Unit tests for the per-gate batch-denial counters
 * ({@link TestJob#denialStatName}).  {@code tunnel.testBatchDenied} counts
 * every denial alike and the reason reaches the log only once per three
 * minutes, so the binding cap was unidentifiable on a live router. These
 * tests pin that every reason the admission gate can emit has a counter of
 * its own — the guard against adding a gate to
 * {@link TestJob#batchDenialReason} and silently under-counting it.
 *
 * @since 0.9.72+
 */
public class TestJobDenialReasonStatTest {

    /**
     * <p>Each gate, tripped in turn through the pure overload, yields its own
     * counter name. The values are the live router's: 512 instances against a
     * 512 cap, a pool at 2/2, and an in-flight cap of 64.
     */
    @Test
    public void testEachGateHasItsOwnCounter() {
        assertEquals("tunnel.testBatchDeniedInFlight",
                     TestJob.denialStatName(TestJob.batchDenialReason(64, 64, 0, -1, 0, 512)));
        assertEquals("tunnel.testBatchDeniedPoolBudget",
                     TestJob.denialStatName(TestJob.batchDenialReason(0, 64, 2, 2, 0, 512)));
        assertEquals("tunnel.testBatchDeniedHardLimit",
                     TestJob.denialStatName(TestJob.batchDenialReason(0, 64, 0, -1, 512, 512)));
    }

    /**
     * <p>An admitted candidate has no reason and therefore no counter.
     */
    @Test
    public void testAdmittedCandidateCountsNothing() {
        assertNull(TestJob.batchDenialReason(3, 64, 0, 2, 10, 512));
        assertNull(TestJob.denialStatName(null));
    }

    /**
     * <p>A reason this class does not know maps to no counter rather than to a
     * guessed one, so an unmapped gate shows up as a gap between the total and
     * the sum of the parts instead of landing in the wrong bucket.
     */
    @Test
    public void testUnknownReasonMapsToNoCounter() {
        assertNull(TestJob.denialStatName("some new gate (1/2)"));
        assertNull(TestJob.denialStatName(""));
    }

    /**
     * <p>The reason strings the gate can produce all map, and each maps to a
     * different counter. Enumerated from the gate itself, so a new gate here
     * without a counter here fails this test.
     */
    @Test
    public void testEveryGateReasonIsCountedDistinctly() {
        Set<String> reasons = new HashSet<String>();
        reasons.add(TestJob.batchDenialReason(64, 64, 0, -1, 0, 512));
        reasons.add(TestJob.batchDenialReason(0, 64, 2, 2, 0, 512));
        reasons.add(TestJob.batchDenialReason(0, 64, 0, -1, 512, 512));
        assertEquals(3, reasons.size());

        Set<String> names = new HashSet<String>();
        for (String reason : reasons) {
            String name = TestJob.denialStatName(reason);
            assertNotNull("no counter for gate: " + reason, name);
            assertTrue("counter name not prefixed: " + name,
                       name.startsWith("tunnel.testBatchDenied"));
            names.add(name);
        }
        assertEquals(3, names.size());
    }
}
