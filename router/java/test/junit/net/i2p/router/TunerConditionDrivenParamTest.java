package net.i2p.router;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Unit tests for which Tuner parameters carry a value across a restart and
 * which start from the code default.
 * <p>{@code BaseParam.restorePersistedValue()} is true, so a parameter reopens at
 * the number last session's measurements left behind. That is correct for a queue
 * sized by this router's own load and wrong for a timeout sized by the path it
 * carried: the number records the worst condition the previous session met, and a
 * fresh session has nothing that decays it. Measured 25 min after a restart on a
 * live router, 93 of 144 parameters sat at a range bound, and six whose only
 * signal is {@code jobQueue.loadRecoveryTime} held values a previous session wrote
 * while that stat recorded no events in this one.
 * <p>The tests are reflection-only: the parameter classes are inner classes of
 * {@code Tuner} and their constructors need a live router context, while the
 * question asked here is which class each parameter belongs to.
 */
public class TunerConditionDrivenParamTest {

    /** Holds the reflection checks over Tuner's parameter class hierarchy. */
    public TunerConditionDrivenParamTest() {
    }

    /**
     * Parameters whose value describes a condition in force when it was written -
     * a path, a load of transit, a load spike. Each must extend
     * {@code Tuner.ConditionDrivenParam} so it starts from the code default.
     */
    private static final String[] CONDITION_DRIVEN = {
        "MaxRTOParam", "MinRTOParam", "RTOMultiplierParam", "MaxRttParam", "InitialRTOParam",
        "MaxResendDelayParam", "MinResendDelayParam", "InitialResendDelayParam",
        "MaxRetransmissionsParam", "ImmediateAckDelayParam", "InitialAckDelayParam",
        "PassiveFlushDelayParam", "SlowStartGrowthParam", "CongestionAvoidanceGrowthParam",
        "MaxSlowStartWindowParam", "InitialWindowSizeParam", "MaxSynResendsParam",
        "InactivityTimeoutParam", "ConnectTimeoutMultiplierParam", "AckFrequencyParam",
        "DataMessageTimeoutParam", "ObEstablishTimeParam", "IbEstablishTimeParam",
        "NtcpEstablishTimeParam", "InitRTOParam", "UdpMaxRtoParam", "MaxSendWindowParam",
        "PostRTOWindowParam", "MinConcurrentMsgsParam", "MaxConcurrentMessagesParam",
        "InitConcurrentMsgsParam", "SentMessagesCleanTimeParam", "OutboundMsgExpirationParam",
        "MaxConcurrentEstablishParam", "MaxQueuedOutboundParam", "MaxConcurrentBuildsParam",
        "BuildRequestTimeoutParam", "BuildFirstHopTimeoutParam",
        "FirstHopFailureThresholdParam", "FirstHopFailureCooldownParam",
        "StaleBuildThresholdParam", "PoolFailureThresholdParam", "PoolBackoffMsParam",
        "TunnelTargetBufferParam", "UntestedMultiplierParam",
        "ConcurrencyThrottleThresholdParam", "ConcurrencyRestoreThresholdParam",
        "LookupLimitParam", "PercentLookupLimitParam", "ActivityWindowParam",
        "GoodDeficitThrottleParam", "TestJobMinDelayParam", "TestJobMaxDelayParam",
        "TestJobMaxPeriodParam", "TestJobMinPeriodParam", "NetDBSearchLimitParam",
        "NetDBMaxSearchTimeParam", "NetDBMaxConcurrentParam", "NetDBSingleSearchTimeParam",
        "LsLookupTimeoutParam", "RiLookupTimeoutParam", "ResendTimeoutParam",
        "ExploreBredthParam", "LeaseResendCountParam", "LossyThresholdParam",
        "TransitThrottleFactorParam", "TunnelGrowthFactorParam", "PerTunnelBweDivisorParam",
        "ReplenishFrequencyParam", "RequeueTimeParam", "ObMsgsPerPumpParam",
        "IbMsgsPerPumpParam", "TransitRejectThresholdParam", "TransitRejectSteepnessParam",
        "TransitLoadWeightParam", "RequestRejectThresholdParam", "RequestRejectSteepnessParam",
        "RequestLoadWeightParam", "RequestThrottleMinParam", "RequestThrottleMaxParam",
        "RequestThrottlePctParam", "RequestThrottleBurstParam",
    };

    /**
     * Parameters that describe this machine: thread pools, queue capacities, key
     * precalculation pools, queue-management thresholds. Their persisted value is a
     * measurement of this router and must keep being restored.
     */
    private static final String[] MACHINE_DRIVEN = {
        "TimerThreadsParam", "HandlerThreadPriorityParam", "RdnsPoolSizeParam",
        "PumperThreadsParam", "PumperQueueCapacityParam", "WriterQueueSizeParam",
        "MaxInboundBufferParam", "MaxStreamsParam", "MaxProfilesParam", "CodelTargetParam",
        "CodelIntervalParam", "REDMinThresholdParam", "REDMaxThresholdParam",
        "XDHPreCalcMinParam", "EDHPreCalcMinParam", "MLKEMPreCalcMinParam",
        "NtcpReaderThreadsParam", "NtcpWriterThreadsParam", "NtcpSendFinisherThreadsParam",
        "SendPoolCapacityParam", "MaxWriteBufsParam", "UDPHandlerThreadsParam",
        "UDPMessageReceiverThreadsParam", "StreamingReceiveWorkersParam",
        "BuildHandlerThreadsParam", "BuildHandlerMaxQueueParam", "InternalQueueSizeParam",
        "PeerOutboundQueueParam", "RequestHighLoadLagParam", "RequestModerateLoadLagParam",
        "RequestHighLoadCpuParam", "RequestModerateLoadCpuParam",
        "RequestSustainedModerateLoadParam",
    };

    /**
     * The marker class exists, is abstract, and overrides the restore policy.
     *
     * @throws Exception if a named parameter class is not declared by Tuner,
     *                   which means the parameter was renamed and this list went stale
     */
    @Test
    public void testConditionDrivenMarkerOverridesTheRestorePolicy() throws Exception {
        Class<?> marker = Class.forName("net.i2p.router.Tuner$ConditionDrivenParam");
        assertTrue("the marker must not be instantiable on its own",
                   Modifier.isAbstract(marker.getModifiers()));
        assertEquals("the marker hangs directly off BaseParam",
                     "net.i2p.router.Tuner$BaseParam", marker.getSuperclass().getName());
        Method m = marker.getDeclaredMethod("restorePersistedValue");
        assertNotNull("the marker is the one place the policy is stated", m);
    }

    /**
     * Every parameter that describes a condition is a subclass of the marker.
     *
     * @throws Exception if a named parameter class is not declared by Tuner,
     *                   which means the parameter was renamed and this list went stale
     */
    @Test
    public void testConditionDrivenParametersExtendTheMarker() throws Exception {
        Class<?> marker = Class.forName("net.i2p.router.Tuner$ConditionDrivenParam");
        for (String name : CONDITION_DRIVEN) {
            Class<?> cls = paramClass(name);
            assertTrue(name + " must start each session from its code default",
                       marker.isAssignableFrom(cls));
        }
    }

    /**
     * A parameter that describes this machine keeps its persisted value: a queue
     * sized by this router's own load is a fact about this router, and walking it
     * back up through the range at every boot costs throughput for no information.
     * @throws Exception if a named parameter class is not declared by Tuner,
     *                   which means the parameter was renamed and this list went stale
     */
    @Test
    public void testMachineDrivenParametersStillRestoreTheirValue() throws Exception {
        Class<?> marker = Class.forName("net.i2p.router.Tuner$ConditionDrivenParam");
        for (String name : MACHINE_DRIVEN) {
            Class<?> cls = paramClass(name);
            assertFalse(name + " describes this machine, not the last network",
                        marker.isAssignableFrom(cls));
        }
    }

    /**
     * The marker exists so the policy is stated once. A parameter that extends it
     * and then overrides the same method again is a contradiction waiting to be
     * read wrong.
     * @throws Exception if a named parameter class is not declared by Tuner,
     *                   which means the parameter was renamed and this list went stale
     */
    @Test
    public void testNoConditionDrivenParameterRestatesThePolicy() throws Exception {
        Set<String> names = new HashSet<>();
        names.addAll(Arrays.asList(CONDITION_DRIVEN));
        for (String name : names) {
            Class<?> cls = paramClass(name);
            try {
                cls.getDeclaredMethod("restorePersistedValue");
                fail(name + " extends the marker and overrides it again");
            } catch (NoSuchMethodException e) {
                // expected - the marker carries it
            }
        }
    }

    /**
     * The two lists are the audit's answer to "why is the Tuner pinned at boot", so
     * they have to stay apart: a name in both would be asserted in both directions
     * and pass in neither.
     */
    @Test
    public void testTheTwoListsDoNotOverlap() {
        Set<String> condition = new HashSet<>(Arrays.asList(CONDITION_DRIVEN));
        for (String name : MACHINE_DRIVEN) {
            assertFalse(name + " is listed as both condition-driven and machine-driven",
                        condition.contains(name));
        }
    }

    /**
     * Looks up one of Tuner's inner parameter classes.
     *
     * @param simpleName the class name as declared in {@code Tuner}, e.g.
     *                   {@code MaxRTOParam}
     * @return the class, never null
     * @throws Exception if the class is not declared by Tuner, which means the
     *                   parameter was renamed and this test's lists went stale
     */
    private static Class<?> paramClass(String simpleName) throws Exception {
        return Class.forName("net.i2p.router.Tuner$" + simpleName);
    }
}
