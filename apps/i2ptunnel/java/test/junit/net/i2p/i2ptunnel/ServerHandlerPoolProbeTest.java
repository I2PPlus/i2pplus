package net.i2p.i2ptunnel;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The live handler-pool probes the Tuner sizes its two thread caps from.
 * <p>The Tuner will not reclaim a handler-thread cap below the capacity the live pools
 * already hold, because lowering the cap resizes those pools and removes threads from
 * the tunnels running them. It can only make that judgement on what the probes report,
 * so the probes have to agree with each other and never answer with a sentinel that
 * reads like a measurement: a -1 here would be taken as a pool of negative size and a
 * busiest pool larger than the sum of all of them would floor the summed cap above the
 * per-tunnel cap, which is a contradiction the caps cannot both satisfy.
 *
 * @since 0.9.72+
 */
public class ServerHandlerPoolProbeTest {

    /** <p>Runs the cases; the probes are static and this test owns no group.</p> */
    public ServerHandlerPoolProbeTest() {
    }

    /**
     * <p>Every probe answers with a count, never a failure sentinel, whether or not a
     * controller group exists yet.
     */
    @Test
    public void theProbesNeverReturnASentinel() {
        assertTrue("pool count " + TunnelControllerGroup.getServerHandlerPoolCount(),
                   TunnelControllerGroup.getServerHandlerPoolCount() >= 0);
        assertTrue("summed max " + TunnelControllerGroup.getLiveServerHandlerMaxThreads(),
                   TunnelControllerGroup.getLiveServerHandlerMaxThreads() >= 0);
        assertTrue("busiest pool " + TunnelControllerGroup.getBusiestServerHandlerPoolThreads(),
                   TunnelControllerGroup.getBusiestServerHandlerPoolThreads() >= 0);
    }

    /**
     * <p>The busiest pool cannot exceed the sum across all pools. The Tuner uses the
     * first to floor the per-tunnel cap and the second to floor the summed cap, and a
     * busiest larger than the sum would order the two caps against each other.
     */
    @Test
    public void theBusiestPoolFitsInsideTheSum() {
        assertTrue(TunnelControllerGroup.getBusiestServerHandlerPoolThreads() <=
                   TunnelControllerGroup.getLiveServerHandlerMaxThreads());
    }

    /**
     * <p>No pools means no capacity held, which is what lets the Tuner reclaim a cap to
     * its own floor while every server tunnel is stopped.
     */
    @Test
    public void noPoolsMeansNoHeldCapacity() {
        if (TunnelControllerGroup.getServerHandlerPoolCount() == 0) {
            assertTrue(TunnelControllerGroup.getLiveServerHandlerMaxThreads() == 0);
            assertTrue(TunnelControllerGroup.getBusiestServerHandlerPoolThreads() == 0);
        }
    }
}
