package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import net.i2p.stat.StatManager;

import org.junit.Test;

/**
 * <p>Unit tests for the batch-gate gauges ({@link TestJob#recordGateGauges}) and
 * their registration.  The values the admission gate compares against the
 * caps were not exported at all, so a denial counter in the thousands could
 * not be attributed to a cap; these tests pin that each value is sampled,
 * that the sample tracks the live state, and that every sampled name is
 * declared — an undeclared name is dropped silently by
 * {@code StatManager.addRateData()}.
 *
 * @since 0.9.72+
 */
public class TestJobGateGaugeTest {

    /** <p>The gauge names, in the order they are sampled. */
    private static final String[] GAUGES = {
        "tunnel.testInstanceCount",
        "tunnel.testInFlightCount",
        "tunnel.testRegisteredCount",
        "tunnel.testParkedCount",
    };

    /**
     * <p>Every gauge is written with the value the state currently holds, so the
     * exported number is the number the gate compared.
     */
    @Test
    public void testSamplesCurrentStateValues() {
        TestJob.BatchState state = new TestJob.BatchState();
        state.totalTestJobs.set(512);
        state.inFlight.set(37);
        state.runningTests.put(Long.valueOf(17L), mock(TestJob.class));
        state.runningTests.put(Long.valueOf(23L), mock(TestJob.class));
        StatManager stats = mock(StatManager.class);

        TestJob.recordGateGauges(state, stats, 4);

        verify(stats).addRateData("tunnel.testInstanceCount", 512L);
        verify(stats).addRateData("tunnel.testInFlightCount", 37L);
        verify(stats).addRateData("tunnel.testRegisteredCount", 2L);
        verify(stats).addRateData("tunnel.testParkedCount", 4L);
    }

    /**
     * <p>An empty state samples zeros rather than nothing at all — a pass with
     * no work is the evidence that the gate is not what bound.
     */
    @Test
    public void testSamplesZerosWhenIdle() {
        TestJob.BatchState state = new TestJob.BatchState();
        StatManager stats = mock(StatManager.class);

        TestJob.recordGateGauges(state, stats, 0);

        for (String name : GAUGES) {
            verify(stats).addRateData(name, 0L);
        }
    }

    /**
     * <p>The instance count and the parked count are separate samples, so a
     * bound full of rounds waiting out a retest delay is distinguishable from
     * one full of rounds on the wire.
     */
    @Test
    public void testParkedInstancesAreCountedSeparately() {
        TestJob.BatchState state = new TestJob.BatchState();
        // 512 slots held, nothing on the wire, nothing registered: the
        // saturation the live router showed and could not explain.
        state.totalTestJobs.set(512);
        StatManager stats = mock(StatManager.class);

        TestJob.recordGateGauges(state, stats, 500);

        verify(stats).addRateData("tunnel.testInstanceCount", 512L);
        verify(stats).addRateData("tunnel.testInFlightCount", 0L);
        verify(stats).addRateData("tunnel.testRegisteredCount", 0L);
        verify(stats).addRateData("tunnel.testParkedCount", 500L);
    }
}
