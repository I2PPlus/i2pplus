package net.i2p.router.web;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import net.i2p.router.CommSystemFacade;
import net.i2p.router.Tuner;
import net.i2p.router.transport.Transport;
import net.i2p.router.transport.udp.UDPTransport;

/**
 * <p>Form handler for the transport tuning page.
 * Persists min/max/step ranges to autotune.config without restart.
 *
 * @since 0.9.70+
 */
public class TuningFormHandler extends FormHandler {

    /**
     * <p>Construct a handler for one tuning-page submission; submitted field
     * values arrive through the setters below and are applied by {@link #processForm()}.
     */
    public TuningFormHandler() {}

    /**
     * <p>A tunable parameter: the property it names and the field-name prefix its row
     * posts. Every parameter the Tuner registers has a band, a default and an auto-tuning
     * toggle, so every row carries all five controls and the save path reads all five -
     * there is nothing per-parameter left to declare.
     */
    static final class Tunable {
        /** <p>The property being tuned. */
        final String prop;
        /** <p>Prefix of the property's Min, Max, Step, Default and Override fields. */
        final String prefix;

        /**
         * <p>Names one tunable property.
         *
         * @param prop the property's name
         * @param prefix the field-name prefix of the row's controls
         */
        Tunable(String prop, String prefix) {
            this.prop = prop;
            this.prefix = prefix;
        }
    }

    /**
     * <p>The parameters the tuner page manages, as property name and form-field prefix.
     * Every parameter the Tuner registers is editable whether or not it appears here -
     * one generated for it if not - so this table only fixes the prefix for the entries
     * whose field names do not follow the dot-stripped convention, and those names must
     * stay stable because the setters below carry them.
     */
    private static final List<Tunable> TUNED = new ArrayList<>(64);
    static {
        Tunable t;
        // Transport
        t = new Tunable("ACK_FREQUENCY", "ackFrequency");
        TUNED.add(t);
        t = new Tunable("DATA_MESSAGE_TIMEOUT", "dataMessageTimeout");
        TUNED.add(t);
        t = new Tunable("MAX_OB_ESTABLISH_TIME", "obEstablishTime");
        TUNED.add(t);
        t = new Tunable("MAX_IB_ESTABLISH_TIME", "ibEstablishTime");
        TUNED.add(t);
        t = new Tunable("i2np.udp.maxConcurrentEstablish", "maxConcurrentEstablish");
        TUNED.add(t);
        // Tunnel
        t = new Tunable("REQUEUE_TIME", "requeueTime");
        TUNED.add(t);
        t = new Tunable("REPLENISH_FREQUENCY", "replenishFrequency");
        TUNED.add(t);
        t = new Tunable("SELECTOR_LOOP_DELAY", "selectorLoopDelay");
        TUNED.add(t);
        t = new Tunable("MAX_OB_MSGS_PER_PUMP", "obMsgsPerPump");
        TUNED.add(t);
        t = new Tunable("MAX_IB_MSGS_PER_PUMP", "ibMsgsPerPump");
        TUNED.add(t);
        // Streaming
        t = new Tunable("INITIAL_WINDOW_SIZE", "initialWindowSize");
        TUNED.add(t);
        t = new Tunable("INITIAL_RTO", "initialRTO");
        TUNED.add(t);
        t = new Tunable("INITIAL_ACK_DELAY", "initialAckDelay");
        TUNED.add(t);
        t = new Tunable("PASSIVE_FLUSH_DELAY", "passiveFlushDelay");
        TUNED.add(t);
        t = new Tunable("MAX_STREAMS", "maxStreams");
        TUNED.add(t);
        // I2CP
        t = new Tunable("CLIENT_WRITER_QUEUE_SIZE", "writerQueueSize");
        TUNED.add(t);
        // CoDel
        t = new Tunable("CODEL_TARGET", "codelTarget");
        TUNED.add(t);
        t = new Tunable("CODEL_INTERVAL", "codelInterval");
        TUNED.add(t);
        // Westwood
        t = new Tunable("WESTWOOD_DECAY_FACTOR", "westwoodDecayFactor");
        TUNED.add(t);
        // Streaming (continued)
        t = new Tunable("i2p.streaming.maxSlowStartWindow", "maxSlowStartWindow");
        TUNED.add(t);
        t = new Tunable("i2p.streaming.maxInboundBuffer", "maxInboundBuffer");
        TUNED.add(t);
        // Buffers & Threads
        t = new Tunable("crypto.x25519.precalcMin", "xdhPreCalcMin");
        TUNED.add(t);
        t = new Tunable("crypto.edh.precalcMin", "edhPrecalcMin");
        TUNED.add(t);
        t = new Tunable("crypto.mlkem.precalcMin", "mlkemPrecalcMin");
        TUNED.add(t);
        t = new Tunable("ntcp.sendFinisher.threads", "ntcpThreads");
        TUNED.add(t);
        t = new Tunable("ntcp.sendFinisher.queueCapacity", "ntcpQueueCapacity");
        TUNED.add(t);
        t = new Tunable("udp.packetHandler.maxThreads", "udpHandlerThreads");
        TUNED.add(t);
        t = new Tunable("router.peerOutboundQueueSize", "peerOutboundQueue");
        TUNED.add(t);
        // Router Core
        t = new Tunable("router.transitThrottleFactor", "transitThrottleFactor");
        TUNED.add(t);
        t = new Tunable("router.throttleRejectExponent", "throttleRejectExponent");
        TUNED.add(t);
        t = new Tunable("router.maxParticipatingTunnels", "maxParticipatingTunnels");
        TUNED.add(t);
        t = new Tunable("router.buildHandlerMaxQueue", "buildHandlerMaxQueue");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.goodDeficitThrottle", "goodDeficitThrottle");
        TUNED.add(t);
        t = new Tunable("router.tunnel.perTunnelBweDivisor", "perTunnelBweDivisor");
        TUNED.add(t);
        t = new Tunable("router.tunnelGrowthFactor", "tunnelGrowthFactor");
        TUNED.add(t);
        t = new Tunable("i2ptunnel.serverHandler.threads", "threads");
        TUNED.add(t);
        t = new Tunable("i2ptunnel.serverHandler.queueCapacity", "serverBacklogQueue");
        TUNED.add(t);
        t = new Tunable("i2ptunnel.server.threads", "serverThreads");
        TUNED.add(t);
        // Streaming congestion
        t = new Tunable("i2p.streaming.maxRTO", "maxRTO");
        TUNED.add(t);
        t = new Tunable("i2p.streaming.maxResendDelay", "maxResendDelay");
        TUNED.add(t);
        t = new Tunable("i2p.streaming.maxRetransmissions", "maxRetransmissions");
        TUNED.add(t);
        t = new Tunable("i2p.streaming.maxRtt", "maxRtt");
        TUNED.add(t);
        t = new Tunable("i2p.streaming.initialResendDelay", "initialResendDelay");
        TUNED.add(t);
        t = new Tunable("i2p.streaming.immediateAckDelay", "immediateAckDelay");
        TUNED.add(t);
        t = new Tunable("i2p.streaming.ackDelayRttDivisor", "ackDelayRttDivisor");
        TUNED.add(t);
        t = new Tunable("i2p.streaming.minResendDelay", "minResendDelay");
        TUNED.add(t);
        t = new Tunable("i2p.streaming.congestionAvoidanceGrowthRateFactor", "congestionAvoidanceGrowth");
        TUNED.add(t);
        t = new Tunable("i2p.streaming.slowStartGrowthRateFactor", "slowStartGrowth");
        TUNED.add(t);
        // NetDB
        t = new Tunable("netdb.searchLimit", "netDBSearchLimit");
        TUNED.add(t);
        t = new Tunable("netdb.maxConcurrent", "netDBMaxConcurrent");
        TUNED.add(t);
        t = new Tunable("netdb.singleSearchTime", "netDBSingleSearchTime");
        TUNED.add(t);
        t = new Tunable("netdb.maxSearchTime", "netDBMaxSearchTime");
        TUNED.add(t);
        t = new Tunable("netdb.resendTimeout", "netDBResendTimeout");
        TUNED.add(t);
        t = new Tunable("netdb.leaseResendCount", "netDBLeaseResend");
        TUNED.add(t);
        t = new Tunable("router.exploreBredth", "exploreBredth");
        TUNED.add(t);
        // Peer management
        t = new Tunable("profileOrganizer.maxProfiles", "maxProfiles");
        TUNED.add(t);
        t = new Tunable("profileOrganizer.minFastPeers", "minFastPeers");
        TUNED.add(t);
        t = new Tunable("profileOrganizer.lossyThreshold", "lossyThreshold");
        TUNED.add(t);
        t = new Tunable("profileOrganizer.maxFastPeers", "maxFastPeers");
        TUNED.add(t);
        t = new Tunable("profileOrganizer.minHighCapacityPeers", "minHighCapPeers");
        TUNED.add(t);
        t = new Tunable("profileOrganizer.maxHighCapacityPeers", "maxHighCapPeers");
        TUNED.add(t);
        // Build timeouts
        t = new Tunable("i2p.tunnel.build.requestTimeout", "buildRequestTimeout");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.build.firstHopTimeout", "buildFirstHopTimeout");
        TUNED.add(t);
// Streaming
        t = new Tunable("CONNECT_TIMEOUT_MULTIPLIER", "connectTimeoutMultiplier");
        TUNED.add(t);
// NetDB
        t = new Tunable("MAX_LS_LOOKUP_TIME", "maxLsLookupTime");
        TUNED.add(t);
        t = new Tunable("MAX_RI_LOOKUP_TIME", "maxRiLookupTime");
        TUNED.add(t);
// Transport
        t = new Tunable("NTCP_ESTABLISH_TIMEOUT", "ntcpEstablishTimeout");
        TUNED.add(t);
// Congestion
        t = new Tunable("RED_MAX_DROP_PROB", "redMaxDropProb");
        TUNED.add(t);
        t = new Tunable("RED_MAX_THRESHOLD", "redMaxThreshold");
        TUNED.add(t);
        t = new Tunable("RED_MIN_THRESHOLD", "redMinThreshold");
        TUNED.add(t);
// I2CP
        t = new Tunable("i2cp.internalQueueSize", "i2cpInternalqueuesize");
        TUNED.add(t);
// Router
        t = new Tunable("i2p.router.handlerThreadPriority", "i2pRouterHandlerthreadpriority");
        TUNED.add(t);
        t = new Tunable("i2p.router.maxDispatchAge", "i2pRouterMaxdispatchage");
        TUNED.add(t);
// Streaming
        t = new Tunable("i2p.streaming.inactivityTimeout", "i2pStreamingInactivitytimeout");
        TUNED.add(t);
        t = new Tunable("i2p.streaming.maxSynResends", "i2pStreamingMaxsynresends");
        TUNED.add(t);
        t = new Tunable("i2p.streaming.maxWindowSize", "i2pStreamingMaxwindowsize");
        TUNED.add(t);
        t = new Tunable("i2p.streaming.minPacingRate", "i2pStreamingMinpacingrate");
        TUNED.add(t);
        t = new Tunable("i2p.streaming.rtoMultiplier", "i2pStreamingRtomultiplier");
        TUNED.add(t);
// Tunnel
        t = new Tunable("i2p.tunnel.build.maxLookupLimit", "i2pTunnelBuildMaxlookuplimit");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.build.percentLookupLimit", "i2pTunnelBuildPercentlookuplimit");
        TUNED.add(t);
// Transit throttles
        t = new Tunable("i2p.tunnel.participatingThrottle.loadWeight", "i2pTunnelParticipatingthrottleLoadweight");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.participatingThrottle.maxLimit", "i2pTunnelParticipatingthrottleMaxlimit");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.participatingThrottle.minLimit", "i2pTunnelParticipatingthrottleMinlimit");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.participatingThrottle.percentLimit", "i2pTunnelParticipatingthrottlePercentlimit");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.participatingThrottle.rejectSteepness", "i2pTunnelParticipatingthrottleRejectsteepness");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.participatingThrottle.rejectThreshold", "i2pTunnelParticipatingthrottleRejectthreshold");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.requestThrottle.burst1sThreshold", "i2pTunnelRequestthrottleBurst1sthreshold");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.requestThrottle.highLoadCpuPct", "i2pTunnelRequestthrottleHighloadcpupct");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.requestThrottle.highLoadLagMs", "i2pTunnelRequestthrottleHighloadlagms");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.requestThrottle.loadWeight", "i2pTunnelRequestthrottleLoadweight");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.requestThrottle.maxLimit", "i2pTunnelRequestthrottleMaxlimit");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.requestThrottle.minLimit", "i2pTunnelRequestthrottleMinlimit");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.requestThrottle.moderateLoadCpuPct", "i2pTunnelRequestthrottleModerateloadcpupct");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.requestThrottle.moderateLoadLagMs", "i2pTunnelRequestthrottleModerateloadlagms");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.requestThrottle.percentLimit", "i2pTunnelRequestthrottlePercentlimit");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.requestThrottle.rejectSteepness", "i2pTunnelRequestthrottleRejectsteepness");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.requestThrottle.rejectThreshold", "i2pTunnelRequestthrottleRejectthreshold");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.requestThrottle.sustainedModerateLoadMs", "i2pTunnelRequestthrottleSustainedmoderateloadms");
        TUNED.add(t);
// Tunnel
        t = new Tunable("i2p.tunnel.socketConnectTimeout", "i2pTunnelSocketconnecttimeout");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.targetBuffer", "i2pTunnelTargetbuffer");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.untestedMultiplier", "i2pTunnelUntestedmultiplier");
        TUNED.add(t);
        t = new Tunable("i2ptunnel.clientRunner.max", "i2ptunnelClientrunnerMax");
        TUNED.add(t);
        t = new Tunable("i2ptunnel.maxConnections", "i2ptunnelMaxconnections");
        TUNED.add(t);
// Transport
        t = new Tunable("ntcp.failsafe.iterationFreq", "ntcpFailsafeIterationfreq");
        TUNED.add(t);
        t = new Tunable("ntcp.maxWriteBufs", "ntcpMaxwritebufs");
        TUNED.add(t);
        t = new Tunable("ntcp.reader.threads", "ntcpReaderThreads");
        TUNED.add(t);
        t = new Tunable("ntcp.sendPool.capacity", "ntcpSendpoolCapacity");
        TUNED.add(t);
        t = new Tunable("ntcp.writer.threads", "ntcpWriterThreads");
        TUNED.add(t);
        t = new Tunable("rdns.corePoolSize", "rdnsCorepoolsize");
        TUNED.add(t);
// Router
        t = new Tunable("router.buildHandlerThreads", "routerBuildhandlerthreads");
        TUNED.add(t);
        t = new Tunable("i2p.timer.threads", "timerThreads");
        TUNED.add(t);
// Transit throttles
        t = new Tunable("router.defaultProcessingTimeThrottle", "routerDefaultprocessingtimethrottle");
        TUNED.add(t);
// Tunnel
        t = new Tunable("tunnel.build.maxConcurrent", "tunnelBuildMaxconcurrent");
        TUNED.add(t);
        t = new Tunable("tunnel.peerSelection.activityWindowMultiplier", "tunnelPeerselectionActivitywindowmultiplier");
        TUNED.add(t);
        t = new Tunable("tunnel.pool.backoffMs", "tunnelPoolBackoffms");
        TUNED.add(t);
        t = new Tunable("tunnel.pool.failureThreshold", "tunnelPoolFailurethreshold");
        TUNED.add(t);
        t = new Tunable("tunnel.pool.rotationReserve", "tunnelPoolRotationreserve");
        TUNED.add(t);
        // Params added to this table after the fact: they were Tuner-tunable but
        // absent from it, so the console rendered their rows read-only. Prefixes
        // follow the existing lower-case, dot-stripped convention and must stay
        // unique across TUNED because the POST handler maps field -> property
        // through this same list.
        t = new Tunable("i2p.tunnel.ivFilterM", "i2ptunnelivFilterM");
        TUNED.add(t);
        t = new Tunable("tunnel.build.staleThreshold", "tunnelbuildstaleThreshold");
        TUNED.add(t);
        t = new Tunable("tunnel.build.concurrencyThrottle", "tunnelbuildconcurrencyThrottle");
        TUNED.add(t);
        t = new Tunable("tunnel.build.firstHopCooldown", "tunnelbuildfirstHopCooldown");
        TUNED.add(t);
        t = new Tunable("tunnel.build.firstHopThreshold", "tunnelbuildfirstHopThreshold");
        TUNED.add(t);
        t = new Tunable("i2p.streaming.receiveWorkerThreads", "i2pstreamingreceiveWorkerThreads");
        TUNED.add(t);
        t = new Tunable("i2ptunnel.serverIO.threads", "i2ptunnelserverIOthreads");
        TUNED.add(t);
        t = new Tunable("i2ptunnel.serverIO.stallTimeoutMs", "i2ptunnelserverIOstallTimeoutMs");
        TUNED.add(t);
        t = new Tunable("ntcp.pumper.maxIdleLps", "ntcppummermaxIdleLps");
        TUNED.add(t);
        t = new Tunable("tunnel.pumper.queueCapacity", "tunnelPumperQueuecapacity");
        TUNED.add(t);
        t = new Tunable("tunnel.pumper.threads", "tunnelPumperThreads");
        TUNED.add(t);
        t = new Tunable("tunnel.testJob.maxQueued", "tunnelTestjobMaxqueued");
        TUNED.add(t);
        t = new Tunable("tunnel.testJob.maxTestDelay", "tunnelTestjobMaxtestdelay");
        TUNED.add(t);
        t = new Tunable("tunnel.testJob.minTestDelay", "tunnelTestjobMintestdelay");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.testJob.maxTestPeriod", "tunnelTestjobMaxtestperiod");
        TUNED.add(t);
        t = new Tunable("i2p.tunnel.testJob.minTestPeriod", "tunnelTestjobMintestperiod");
        TUNED.add(t);
// Transport
        t = new Tunable("udp.establish.maxQueuedOutbound", "udpEstablishMaxqueuedoutbound");
        TUNED.add(t);
        t = new Tunable("udp.peer.concurrentMaxMessages", "udpPeerConcurrentmaxmessages");
        TUNED.add(t);
        t = new Tunable("udp.peer.initConcurrentMsgs", "udpPeerInitconcurrentmsgs");
        TUNED.add(t);
        t = new Tunable("udp.peer.initRTO", "udpPeerInitrto");
        TUNED.add(t);
        t = new Tunable("udp.peer.maxRTO", "udpPeerMaxrto");
        TUNED.add(t);
        t = new Tunable("udp.peer.maxSendWindow", "udpPeerMaxsendwindow");
        TUNED.add(t);
        t = new Tunable("udp.peer.minConcurrentMsgs", "udpPeerMinconcurrentmsgs");
        TUNED.add(t);
        t = new Tunable("udp.peer.minRTO", "udpPeerMinrto");
        TUNED.add(t);
        t = new Tunable("udp.peer.outboundMsgExpiration", "udpPeerOutboundmsgexpiration");
        TUNED.add(t);
        t = new Tunable("udp.peer.postRTOWindowMTUs", "udpPeerPostrtowindowmtus");
        TUNED.add(t);
        t = new Tunable("udp.peer.sentMessagesCleanTime", "udpPeerSentmessagescleantime");
        TUNED.add(t);
    }

    /** <p>Form field values submitted via jsp:setProperty, keyed by field name. */
    private final Map<String, String> _formValues = new HashMap<>(128);

    /**
     * <p>Field prefixes the table already uses, so a generated prefix can be checked
     * against them. Built once from {@link #TUNED}.
     */
    private static final Set<String> TABLE_PREFIXES = new HashSet<>(128);
    static {
        for (Tunable t : TUNED)
            TABLE_PREFIXES.add(t.prefix);
    }

    /**
     * <p>Field prefix generated for a parameter the table does not name: the name
     * with its dots removed and the first letter lowered, the convention the newer table
     * entries follow. If the table already owns that prefix for another parameter, the
     * name with its dots kept is used instead, since parameter names are unique.
     *
     * @param prop the Tuner param name
     * @return a prefix for the row's Min, Max, Step, Default and Override fields
     * @since 0.9.72+
     */
    static String generatedPrefix(String prop) {
        String gen = prop.replace(".", "");
        gen = Character.toLowerCase(gen.charAt(0)) + gen.substring(1);
        return TABLE_PREFIXES.contains(gen) ? prop : gen;
    }

    /**
     * <p>The tunable entry for a parameter: the table's if it names one, otherwise one
     * generated for it. The rule is stateless, so the page that renders a row's input
     * names and the save path that reads them always agree.
     *
     * @param prop the Tuner param name
     * @return the entry that decides the row's field names, never null
     * @since 0.9.72+
     */
    static Tunable tunableFor(String prop) {
        for (Tunable t : TUNED) {
            if (t.prop.equals(prop))
                return t;
        }
        return new Tunable(prop, generatedPrefix(prop));
    }

    /**
     * <p>The hand-maintained table of parameters, for the checks that its prefixes stay
     * unique and that a generated prefix does not land on one it already owns.
     *
     * @return one entry per parameter the table names
     * @since 0.9.72+
     */
    static List<Tunable> tableTunables() {
        return TUNED;
    }

    /**
     * <p>Every parameter the page can write: the table, then every parameter the Tuner
     * registers that the table does not name.
     * <p>The table is a hand-maintained list and the Tuner's parameter list is not, so a
     * parameter added to the Tuner without an entry here used to render read-only, and an
     * entry added here without the matching setters rendered editable inputs whose values
     * were thrown away. Neither is a choice any more: the row controls come from the
     * parameter, and the submitted values are read from the request as well as from the
     * setters.
     *
     * @param tuner the router's tuner, or null when the autotuner is not running
     * @return one entry per editable parameter, table entries first, prefixes unique
     * @since 0.9.72+
     */
    static List<Tunable> editableTunables(Tuner tuner) {
        List<Tunable> all = new ArrayList<>(TUNED);
        if (tuner == null)
            return all;
        Set<String> named = new HashSet<>(TUNED.size() * 2);
        for (Tunable t : TUNED)
            named.add(t.prop);
        for (Tuner.ParamSnapshot s : tuner.getSnapshots()) {
            if (named.contains(s.name))
                continue;
            named.add(s.name);
            all.add(tunableFor(s.name));
        }
        return all;
    }

    /**
     * <p>The submitted value of one form field.
     * <p>A field whose parameter has no setter in this class never reaches
     * {@link #_formValues} - {@code jsp:setProperty property="*"} skips a parameter with
     * no matching setter, silently - so fall back to the parameter map the page include
     * hands over. Without that, an input rendered for such a parameter accepts a value,
     * reports "Tuning ranges saved", and writes nothing.
     *
     * @param name the field name, e.g. {@code tunnelbuildfirstHopCooldownMin}
     * @return the submitted text, or null when the field was not posted
     * @since 0.9.72+
     */
    private String field(String name) {
        String v = _formValues.get(name);
        if (v != null)
            return v;
        if (_settings == null)
            return null;
        Object o = _settings.get(name);
        if (o instanceof String[]) {
            String[] arr = (String[]) o;
            return arr.length > 0 ? arr[0] : null;
        }
        return o != null ? o.toString() : null;
    }

    /**
     * <p>Collect the band, default and auto-tuning fields of the given parameters into
     * autotune property keys, without touching the tuner or the session. Every parameter
     * has all five, so all five are read.
     *
     * @param tunables the parameters whose fields to read
     * @return property key to validated value, empty when nothing was submitted
     * @since 0.9.72+
     */
    Map<String, String> collectChanges(List<Tunable> tunables) {
        Map<String, String> changes = new HashMap<>();
        for (Tunable t : tunables) {
            saveField(changes, t.prop, "Min", field(t.prefix + "Min"));
            saveField(changes, t.prop, "Max", field(t.prefix + "Max"));
            saveField(changes, t.prop, "Step", field(t.prefix + "Step"));
            saveField(changes, t.prop, "Default", field(t.prefix + "Default"));
        }
        return changes;
    }

    /**
     * <p>The auto-tuning toggle of each given parameter, as a tuner call, or null when the
     * field was not posted for it.
     *
     * @param tunables the parameters whose toggles to read
     * @return parameter name to the posted text, empty when nothing was submitted
     * @since 0.9.72+
     */
    Map<String, String> collectOverrides(List<Tunable> tunables) {
        Map<String, String> overrides = new HashMap<>();
        for (Tunable t : tunables) {
            String v = field(t.prefix + "Override");
            if (v != null)
                overrides.put(t.prop, v);
        }
        return overrides;
    }

    /**
     * <p>Record the Default control for the ACK_FREQUENCY Tuner param: the default
     * the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by {@link #saveField}
     */
    public void setAckFrequencyDefault(String v) { _formValues.put("ackFrequencyDefault", v); }
    /**
     * <p>Record the Max control for the ACK_FREQUENCY Tuner param: the ceiling the
     * auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setAckFrequencyMax(String v) { _formValues.put("ackFrequencyMax", v); }
    /**
     * <p>Record the Min control for the ACK_FREQUENCY Tuner param: the floor the
     * auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setAckFrequencyMin(String v) { _formValues.put("ackFrequencyMin", v); }
    /**
     * <p>Record the Override control for the ACK_FREQUENCY Tuner param: negative
     * resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setAckFrequencyOverride(String v) { _formValues.put("ackFrequencyOverride", v); }
    /**
     * <p>Record the Step control for the ACK_FREQUENCY Tuner param: the largest
     * change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setAckFrequencyStep(String v) { _formValues.put("ackFrequencyStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.tunnel.build.firstHopTimeout} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setBuildFirstHopTimeoutDefault(String v) { _formValues.put("buildFirstHopTimeoutDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.tunnel.build.firstHopTimeout} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setBuildFirstHopTimeoutMax(String v) { _formValues.put("buildFirstHopTimeoutMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.tunnel.build.firstHopTimeout} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setBuildFirstHopTimeoutMin(String v) { _formValues.put("buildFirstHopTimeoutMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.tunnel.build.firstHopTimeout}
     * Tuner param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setBuildFirstHopTimeoutOverride(String v) { _formValues.put("buildFirstHopTimeoutOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.tunnel.build.firstHopTimeout} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setBuildFirstHopTimeoutStep(String v) { _formValues.put("buildFirstHopTimeoutStep", v); }
    /**
     * <p>Record the Default control for the {@code router.buildHandlerMaxQueue} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setBuildHandlerMaxQueueDefault(String v) { _formValues.put("buildHandlerMaxQueueDefault", v); }
    /**
     * <p>Record the Max control for the {@code router.buildHandlerMaxQueue} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setBuildHandlerMaxQueueMax(String v) { _formValues.put("buildHandlerMaxQueueMax", v); }
    /**
     * <p>Record the Min control for the {@code router.buildHandlerMaxQueue} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setBuildHandlerMaxQueueMin(String v) { _formValues.put("buildHandlerMaxQueueMin", v); }
    /**
     * <p>Record the Override control for the {@code router.buildHandlerMaxQueue} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setBuildHandlerMaxQueueOverride(String v) { _formValues.put("buildHandlerMaxQueueOverride", v); }
    /**
     * <p>Record the Step control for the {@code router.buildHandlerMaxQueue} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setBuildHandlerMaxQueueStep(String v) { _formValues.put("buildHandlerMaxQueueStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.tunnel.build.requestTimeout} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setBuildRequestTimeoutDefault(String v) { _formValues.put("buildRequestTimeoutDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.tunnel.build.requestTimeout} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setBuildRequestTimeoutMax(String v) { _formValues.put("buildRequestTimeoutMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.tunnel.build.requestTimeout} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setBuildRequestTimeoutMin(String v) { _formValues.put("buildRequestTimeoutMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.tunnel.build.requestTimeout} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setBuildRequestTimeoutOverride(String v) { _formValues.put("buildRequestTimeoutOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.tunnel.build.requestTimeout} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setBuildRequestTimeoutStep(String v) { _formValues.put("buildRequestTimeoutStep", v); }
    /**
     * <p>Record the Default control for the CODEL_INTERVAL Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setCodelIntervalDefault(String v) { _formValues.put("codelIntervalDefault", v); }
    /**
     * <p>Record the Max control for the CODEL_INTERVAL Tuner param: the ceiling
     * the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setCodelIntervalMax(String v) { _formValues.put("codelIntervalMax", v); }
    /**
     * <p>Record the Min control for the CODEL_INTERVAL Tuner param: the floor the
     * auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setCodelIntervalMin(String v) { _formValues.put("codelIntervalMin", v); }
    /**
     * <p>Record the Override control for the CODEL_INTERVAL Tuner param: negative
     * resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setCodelIntervalOverride(String v) { _formValues.put("codelIntervalOverride", v); }
    /**
     * <p>Record the Step control for the CODEL_INTERVAL Tuner param: the largest
     * change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setCodelIntervalStep(String v) { _formValues.put("codelIntervalStep", v); }
    /**
     * <p>Record the Default control for the CODEL_TARGET Tuner param: the default
     * the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setCodelTargetDefault(String v) { _formValues.put("codelTargetDefault", v); }
    /**
     * <p>Record the Max control for the CODEL_TARGET Tuner param: the ceiling the
     * auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setCodelTargetMax(String v) { _formValues.put("codelTargetMax", v); }
    /**
     * <p>Record the Min control for the CODEL_TARGET Tuner param: the floor the
     * auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setCodelTargetMin(String v) { _formValues.put("codelTargetMin", v); }
    /**
     * <p>Record the Override control for the CODEL_TARGET Tuner param: negative
     * resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setCodelTargetOverride(String v) { _formValues.put("codelTargetOverride", v); }
    /**
     * <p>Record the Step control for the CODEL_TARGET Tuner param: the largest
     * change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setCodelTargetStep(String v) { _formValues.put("codelTargetStep", v); }
    /**
     * <p>Record the Default control for the
     * {@code i2p.streaming.congestionAvoidanceGrowthRateFactor} Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setCongestionAvoidanceGrowthDefault(String v) { _formValues.put("congestionAvoidanceGrowthDefault", v); }
    /**
     * <p>Record the Override control for the
     * {@code i2p.streaming.congestionAvoidanceGrowthRateFactor} Tuner param: negative
     * resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setCongestionAvoidanceGrowthOverride(String v) { _formValues.put("congestionAvoidanceGrowthOverride", v); }
    /**
     * <p>Record the Default control for the DATA_MESSAGE_TIMEOUT Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setDataMessageTimeoutDefault(String v) { _formValues.put("dataMessageTimeoutDefault", v); }
    /**
     * <p>Record the Max control for the DATA_MESSAGE_TIMEOUT Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setDataMessageTimeoutMax(String v) { _formValues.put("dataMessageTimeoutMax", v); }
    /**
     * <p>Record the Min control for the DATA_MESSAGE_TIMEOUT Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setDataMessageTimeoutMin(String v) { _formValues.put("dataMessageTimeoutMin", v); }
    /**
     * <p>Record the Override control for the DATA_MESSAGE_TIMEOUT Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setDataMessageTimeoutOverride(String v) { _formValues.put("dataMessageTimeoutOverride", v); }
    /**
     * <p>Record the Step control for the DATA_MESSAGE_TIMEOUT Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setDataMessageTimeoutStep(String v) { _formValues.put("dataMessageTimeoutStep", v); }
    /**
     * <p>Record the Default control for the {@code crypto.edh.precalcMin} Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setEdhPrecalcMinDefault(String v) { _formValues.put("edhPrecalcMinDefault", v); }
    /**
     * <p>Record the Max control for the {@code crypto.edh.precalcMin} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setEdhPrecalcMinMax(String v) { _formValues.put("edhPrecalcMinMax", v); }
    /**
     * <p>Record the Min control for the {@code crypto.edh.precalcMin} Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setEdhPrecalcMinMin(String v) { _formValues.put("edhPrecalcMinMin", v); }
    /**
     * <p>Record the Override control for the {@code crypto.edh.precalcMin} Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setEdhPrecalcMinOverride(String v) { _formValues.put("edhPrecalcMinOverride", v); }
    /**
     * <p>Record the Step control for the {@code crypto.edh.precalcMin} Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setEdhPrecalcMinStep(String v) { _formValues.put("edhPrecalcMinStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.tunnel.goodDeficitThrottle} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setGoodDeficitThrottleDefault(String v) { _formValues.put("goodDeficitThrottleDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.tunnel.goodDeficitThrottle} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setGoodDeficitThrottleMax(String v) { _formValues.put("goodDeficitThrottleMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.tunnel.goodDeficitThrottle} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setGoodDeficitThrottleMin(String v) { _formValues.put("goodDeficitThrottleMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.tunnel.goodDeficitThrottle} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setGoodDeficitThrottleOverride(String v) { _formValues.put("goodDeficitThrottleOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.tunnel.goodDeficitThrottle} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setGoodDeficitThrottleStep(String v) { _formValues.put("goodDeficitThrottleStep", v); }
    /**
     * <p>Record the Default control for the MAX_IB_ESTABLISH_TIME Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setIbEstablishTimeDefault(String v) { _formValues.put("ibEstablishTimeDefault", v); }
    /**
     * <p>Record the Max control for the MAX_IB_ESTABLISH_TIME Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setIbEstablishTimeMax(String v) { _formValues.put("ibEstablishTimeMax", v); }
    /**
     * <p>Record the Min control for the MAX_IB_ESTABLISH_TIME Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setIbEstablishTimeMin(String v) { _formValues.put("ibEstablishTimeMin", v); }
    /**
     * <p>Record the Override control for the MAX_IB_ESTABLISH_TIME Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setIbEstablishTimeOverride(String v) { _formValues.put("ibEstablishTimeOverride", v); }
    /**
     * <p>Record the Step control for the MAX_IB_ESTABLISH_TIME Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setIbEstablishTimeStep(String v) { _formValues.put("ibEstablishTimeStep", v); }
    /**
     * <p>Record the Default control for the MAX_IB_MSGS_PER_PUMP Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setIbMsgsPerPumpDefault(String v) { _formValues.put("ibMsgsPerPumpDefault", v); }
    /**
     * <p>Record the Max control for the MAX_IB_MSGS_PER_PUMP Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setIbMsgsPerPumpMax(String v) { _formValues.put("ibMsgsPerPumpMax", v); }
    /**
     * <p>Record the Min control for the MAX_IB_MSGS_PER_PUMP Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setIbMsgsPerPumpMin(String v) { _formValues.put("ibMsgsPerPumpMin", v); }
    /**
     * <p>Record the Override control for the MAX_IB_MSGS_PER_PUMP Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setIbMsgsPerPumpOverride(String v) { _formValues.put("ibMsgsPerPumpOverride", v); }
    /**
     * <p>Record the Step control for the MAX_IB_MSGS_PER_PUMP Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setIbMsgsPerPumpStep(String v) { _formValues.put("ibMsgsPerPumpStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.streaming.immediateAckDelay} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setImmediateAckDelayDefault(String v) { _formValues.put("immediateAckDelayDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.streaming.immediateAckDelay} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setImmediateAckDelayMax(String v) { _formValues.put("immediateAckDelayMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.streaming.immediateAckDelay} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setImmediateAckDelayMin(String v) { _formValues.put("immediateAckDelayMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.streaming.immediateAckDelay} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setImmediateAckDelayOverride(String v) { _formValues.put("immediateAckDelayOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.streaming.immediateAckDelay} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setImmediateAckDelayStep(String v) { _formValues.put("immediateAckDelayStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.streaming.ackDelayRttDivisor} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setAckDelayRttDivisorDefault(String v) { _formValues.put("ackDelayRttDivisorDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.streaming.ackDelayRttDivisor} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setAckDelayRttDivisorMax(String v) { _formValues.put("ackDelayRttDivisorMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.streaming.ackDelayRttDivisor} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setAckDelayRttDivisorMin(String v) { _formValues.put("ackDelayRttDivisorMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.streaming.ackDelayRttDivisor} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setAckDelayRttDivisorOverride(String v) { _formValues.put("ackDelayRttDivisorOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.streaming.ackDelayRttDivisor} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setAckDelayRttDivisorStep(String v) { _formValues.put("ackDelayRttDivisorStep", v); }
    /**
     * <p>Record the Default control for the INITIAL_ACK_DELAY Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setInitialAckDelayDefault(String v) { _formValues.put("initialAckDelayDefault", v); }
    /**
     * <p>Record the Max control for the INITIAL_ACK_DELAY Tuner param: the ceiling
     * the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setInitialAckDelayMax(String v) { _formValues.put("initialAckDelayMax", v); }
    /**
     * <p>Record the Min control for the INITIAL_ACK_DELAY Tuner param: the floor
     * the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setInitialAckDelayMin(String v) { _formValues.put("initialAckDelayMin", v); }
    /**
     * <p>Record the Override control for the INITIAL_ACK_DELAY Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setInitialAckDelayOverride(String v) { _formValues.put("initialAckDelayOverride", v); }
    /**
     * <p>Record the Step control for the INITIAL_ACK_DELAY Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setInitialAckDelayStep(String v) { _formValues.put("initialAckDelayStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.streaming.initialResendDelay} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setInitialResendDelayDefault(String v) { _formValues.put("initialResendDelayDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.streaming.initialResendDelay} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setInitialResendDelayMax(String v) { _formValues.put("initialResendDelayMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.streaming.initialResendDelay} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setInitialResendDelayMin(String v) { _formValues.put("initialResendDelayMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.streaming.initialResendDelay}
     * Tuner param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setInitialResendDelayOverride(String v) { _formValues.put("initialResendDelayOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.streaming.initialResendDelay} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setInitialResendDelayStep(String v) { _formValues.put("initialResendDelayStep", v); }
    /**
     * <p>Record the Default control for the INITIAL_RTO Tuner param: the default
     * the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setInitialRTODefault(String v) { _formValues.put("initialRTODefault", v); }
    /**
     * <p>Record the Max control for the INITIAL_RTO Tuner param: the ceiling the
     * auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setInitialRTOMax(String v) { _formValues.put("initialRTOMax", v); }
    /**
     * <p>Record the Min control for the INITIAL_RTO Tuner param: the floor the
     * auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setInitialRTOMin(String v) { _formValues.put("initialRTOMin", v); }
    /**
     * <p>Record the Override control for the INITIAL_RTO Tuner param: negative
     * resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setInitialRTOOverride(String v) { _formValues.put("initialRTOOverride", v); }
    /**
     * <p>Record the Step control for the INITIAL_RTO Tuner param: the largest
     * change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setInitialRTOStep(String v) { _formValues.put("initialRTOStep", v); }
    /**
     * <p>Record the Default control for the INITIAL_WINDOW_SIZE Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setInitialWindowSizeDefault(String v) { _formValues.put("initialWindowSizeDefault", v); }
    /**
     * <p>Record the Max control for the INITIAL_WINDOW_SIZE Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setInitialWindowSizeMax(String v) { _formValues.put("initialWindowSizeMax", v); }
    /**
     * <p>Record the Min control for the INITIAL_WINDOW_SIZE Tuner param: the floor
     * the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setInitialWindowSizeMin(String v) { _formValues.put("initialWindowSizeMin", v); }
    /**
     * <p>Record the Override control for the INITIAL_WINDOW_SIZE Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setInitialWindowSizeOverride(String v) { _formValues.put("initialWindowSizeOverride", v); }
    /**
     * <p>Record the Step control for the INITIAL_WINDOW_SIZE Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setInitialWindowSizeStep(String v) { _formValues.put("initialWindowSizeStep", v); }
    /**
     * <p>Record the Default control for the {@code i2np.udp.maxConcurrentEstablish} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setMaxConcurrentEstablishDefault(String v) { _formValues.put("maxConcurrentEstablishDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2np.udp.maxConcurrentEstablish} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setMaxConcurrentEstablishMax(String v) { _formValues.put("maxConcurrentEstablishMax", v); }
    /**
     * <p>Record the Min control for the {@code i2np.udp.maxConcurrentEstablish} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setMaxConcurrentEstablishMin(String v) { _formValues.put("maxConcurrentEstablishMin", v); }
    /**
     * <p>Record the Override control for the {@code i2np.udp.maxConcurrentEstablish} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setMaxConcurrentEstablishOverride(String v) { _formValues.put("maxConcurrentEstablishOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2np.udp.maxConcurrentEstablish} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setMaxConcurrentEstablishStep(String v) { _formValues.put("maxConcurrentEstablishStep", v); }
    /**
     * <p>Record the Default control for the profileOrganizer.maxFastPeers Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setMaxFastPeersDefault(String v) { _formValues.put("maxFastPeersDefault", v); }
    /**
     * <p>Record the Max control for the profileOrganizer.maxFastPeers Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setMaxFastPeersMax(String v) { _formValues.put("maxFastPeersMax", v); }
    /**
     * <p>Record the Min control for the profileOrganizer.maxFastPeers Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setMaxFastPeersMin(String v) { _formValues.put("maxFastPeersMin", v); }
    /**
     * <p>Record the Step control for the profileOrganizer.maxFastPeers Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setMaxFastPeersStep(String v) { _formValues.put("maxFastPeersStep", v); }
    /**
     * <p>Record the Default control for the profileOrganizer.maxHighCapacityPeers
     * Tuner param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setMaxHighCapPeersDefault(String v) { _formValues.put("maxHighCapPeersDefault", v); }
    /**
     * <p>Record the Max control for the profileOrganizer.maxHighCapacityPeers
     * Tuner param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setMaxHighCapPeersMax(String v) { _formValues.put("maxHighCapPeersMax", v); }
    /**
     * <p>Record the Min control for the profileOrganizer.maxHighCapacityPeers
     * Tuner param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setMaxHighCapPeersMin(String v) { _formValues.put("maxHighCapPeersMin", v); }
    /**
     * <p>Record the Step control for the profileOrganizer.maxHighCapacityPeers
     * Tuner param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setMaxHighCapPeersStep(String v) { _formValues.put("maxHighCapPeersStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.streaming.maxInboundBuffer} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setMaxInboundBufferDefault(String v) { _formValues.put("maxInboundBufferDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.streaming.maxInboundBuffer} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setMaxInboundBufferMax(String v) { _formValues.put("maxInboundBufferMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.streaming.maxInboundBuffer} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setMaxInboundBufferMin(String v) { _formValues.put("maxInboundBufferMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.streaming.maxInboundBuffer} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setMaxInboundBufferOverride(String v) { _formValues.put("maxInboundBufferOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.streaming.maxInboundBuffer} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setMaxInboundBufferStep(String v) { _formValues.put("maxInboundBufferStep", v); }
    /**
     * <p>Record the Default control for the MAX_STREAMS Tuner param: the default
     * the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setMaxStreamsDefault(String v) { _formValues.put("maxStreamsDefault", v); }
    /**
     * <p>Record the Max control for the MAX_STREAMS Tuner param: the ceiling the
     * auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setMaxStreamsMax(String v) { _formValues.put("maxStreamsMax", v); }
    /**
     * <p>Record the Min control for the MAX_STREAMS Tuner param: the floor the
     * auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setMaxStreamsMin(String v) { _formValues.put("maxStreamsMin", v); }
    /**
     * <p>Record the Override control for the MAX_STREAMS Tuner param: negative
     * resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setMaxStreamsOverride(String v) { _formValues.put("maxStreamsOverride", v); }
    /**
     * <p>Record the Step control for the MAX_STREAMS Tuner param: the largest
     * change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setMaxStreamsStep(String v) { _formValues.put("maxStreamsStep", v); }
    /**
     * <p>Record the Default control for the {@code router.maxParticipatingTunnels} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setMaxParticipatingTunnelsDefault(String v) { _formValues.put("maxParticipatingTunnelsDefault", v); }
    /**
     * <p>Record the Max control for the {@code router.maxParticipatingTunnels} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setMaxParticipatingTunnelsMax(String v) { _formValues.put("maxParticipatingTunnelsMax", v); }
    /**
     * <p>Record the Min control for the {@code router.maxParticipatingTunnels} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setMaxParticipatingTunnelsMin(String v) { _formValues.put("maxParticipatingTunnelsMin", v); }
    /**
     * <p>Record the Override control for the {@code router.maxParticipatingTunnels} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setMaxParticipatingTunnelsOverride(String v) { _formValues.put("maxParticipatingTunnelsOverride", v); }
    /**
     * <p>Record the Step control for the {@code router.maxParticipatingTunnels} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setMaxParticipatingTunnelsStep(String v) { _formValues.put("maxParticipatingTunnelsStep", v); }
    /**
     * <p>Record the Default control for the profileOrganizer.maxProfiles Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setMaxProfilesDefault(String v) { _formValues.put("maxProfilesDefault", v); }
    /**
     * <p>Record the Max control for the profileOrganizer.maxProfiles Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setMaxProfilesMax(String v) { _formValues.put("maxProfilesMax", v); }
    /**
     * <p>Record the Min control for the profileOrganizer.maxProfiles Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setMaxProfilesMin(String v) { _formValues.put("maxProfilesMin", v); }
    /**
     * <p>Record the Override control for the profileOrganizer.maxProfiles Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setMaxProfilesOverride(String v) { _formValues.put("maxProfilesOverride", v); }
    /**
     * <p>Record the Step control for the profileOrganizer.maxProfiles Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setMaxProfilesStep(String v) { _formValues.put("maxProfilesStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.streaming.maxResendDelay} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setMaxResendDelayDefault(String v) { _formValues.put("maxResendDelayDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.streaming.maxResendDelay} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setMaxResendDelayMax(String v) { _formValues.put("maxResendDelayMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.streaming.maxResendDelay} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setMaxResendDelayMin(String v) { _formValues.put("maxResendDelayMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.streaming.maxResendDelay} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setMaxResendDelayOverride(String v) { _formValues.put("maxResendDelayOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.streaming.maxResendDelay} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setMaxResendDelayStep(String v) { _formValues.put("maxResendDelayStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.streaming.maxRetransmissions} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setMaxRetransmissionsDefault(String v) { _formValues.put("maxRetransmissionsDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.streaming.maxRetransmissions} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setMaxRetransmissionsMax(String v) { _formValues.put("maxRetransmissionsMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.streaming.maxRetransmissions} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setMaxRetransmissionsMin(String v) { _formValues.put("maxRetransmissionsMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.streaming.maxRetransmissions}
     * Tuner param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setMaxRetransmissionsOverride(String v) { _formValues.put("maxRetransmissionsOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.streaming.maxRetransmissions} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setMaxRetransmissionsStep(String v) { _formValues.put("maxRetransmissionsStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.streaming.maxRTO} Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setMaxRTODefault(String v) { _formValues.put("maxRTODefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.streaming.maxRTO} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setMaxRTOMax(String v) { _formValues.put("maxRTOMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.streaming.maxRTO} Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setMaxRTOMin(String v) { _formValues.put("maxRTOMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.streaming.maxRTO} Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setMaxRTOOverride(String v) { _formValues.put("maxRTOOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.streaming.maxRTO} Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setMaxRTOStep(String v) { _formValues.put("maxRTOStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.streaming.maxRtt} Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setMaxRttDefault(String v) { _formValues.put("maxRttDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.streaming.maxRtt} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setMaxRttMax(String v) { _formValues.put("maxRttMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.streaming.maxRtt} Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setMaxRttMin(String v) { _formValues.put("maxRttMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.streaming.maxRtt} Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setMaxRttOverride(String v) { _formValues.put("maxRttOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.streaming.maxRtt} Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setMaxRttStep(String v) { _formValues.put("maxRttStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.streaming.maxSlowStartWindow} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setMaxSlowStartWindowDefault(String v) { _formValues.put("maxSlowStartWindowDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.streaming.maxSlowStartWindow} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setMaxSlowStartWindowMax(String v) { _formValues.put("maxSlowStartWindowMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.streaming.maxSlowStartWindow} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setMaxSlowStartWindowMin(String v) { _formValues.put("maxSlowStartWindowMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.streaming.maxSlowStartWindow}
     * Tuner param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setMaxSlowStartWindowOverride(String v) { _formValues.put("maxSlowStartWindowOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.streaming.maxSlowStartWindow} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setMaxSlowStartWindowStep(String v) { _formValues.put("maxSlowStartWindowStep", v); }
    /**
     * <p>Record the Default control for the profileOrganizer.minFastPeers Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setMinFastPeersDefault(String v) { _formValues.put("minFastPeersDefault", v); }
    /**
     * <p>Record the Max control for the profileOrganizer.minFastPeers Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setMinFastPeersMax(String v) { _formValues.put("minFastPeersMax", v); }
    /**
     * <p>Record the Min control for the profileOrganizer.minFastPeers Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setMinFastPeersMin(String v) { _formValues.put("minFastPeersMin", v); }
    /**
     * <p>Record the Override control for the profileOrganizer.minFastPeers Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setMinFastPeersOverride(String v) { _formValues.put("minFastPeersOverride", v); }
    /**
     * <p>Record the Step control for the profileOrganizer.minFastPeers Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setMinFastPeersStep(String v) { _formValues.put("minFastPeersStep", v); }
    /**
     * <p>Record the Default control for the profileOrganizer.minHighCapacityPeers
     * Tuner param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setMinHighCapPeersDefault(String v) { _formValues.put("minHighCapPeersDefault", v); }
    /**
     * <p>Record the Max control for the profileOrganizer.minHighCapacityPeers
     * Tuner param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setMinHighCapPeersMax(String v) { _formValues.put("minHighCapPeersMax", v); }
    /**
     * <p>Record the Min control for the profileOrganizer.minHighCapacityPeers
     * Tuner param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setMinHighCapPeersMin(String v) { _formValues.put("minHighCapPeersMin", v); }
    /**
     * <p>Record the Step control for the profileOrganizer.minHighCapacityPeers
     * Tuner param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setMinHighCapPeersStep(String v) { _formValues.put("minHighCapPeersStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.streaming.minResendDelay} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setMinResendDelayDefault(String v) { _formValues.put("minResendDelayDefault", v); }
    /**
     * <p>Record the Override control for the {@code i2p.streaming.minResendDelay} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setMinResendDelayOverride(String v) { _formValues.put("minResendDelayOverride", v); }
    /**
     * <p>Record the Default control for the {@code crypto.mlkem.precalcMin} Tuner param:
     * the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setMlkemPrecalcMinDefault(String v) { _formValues.put("mlkemPrecalcMinDefault", v); }
    /**
     * <p>Record the Max control for the {@code crypto.mlkem.precalcMin} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setMlkemPrecalcMinMax(String v) { _formValues.put("mlkemPrecalcMinMax", v); }
    /**
     * <p>Record the Min control for the {@code crypto.mlkem.precalcMin} Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setMlkemPrecalcMinMin(String v) { _formValues.put("mlkemPrecalcMinMin", v); }
    /**
     * <p>Record the Override control for the {@code crypto.mlkem.precalcMin} Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setMlkemPrecalcMinOverride(String v) { _formValues.put("mlkemPrecalcMinOverride", v); }
    /**
     * <p>Record the Step control for the {@code crypto.mlkem.precalcMin} Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setMlkemPrecalcMinStep(String v) { _formValues.put("mlkemPrecalcMinStep", v); }
    /**
     * <p>Record the Default control for the {@code netdb.maxConcurrent} Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setNetDBMaxConcurrentDefault(String v) { _formValues.put("netDBMaxConcurrentDefault", v); }
    /**
     * <p>Record the Max control for the {@code netdb.maxConcurrent} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setNetDBMaxConcurrentMax(String v) { _formValues.put("netDBMaxConcurrentMax", v); }
    /**
     * <p>Record the Min control for the {@code netdb.maxConcurrent} Tuner param: the floor
     * the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setNetDBMaxConcurrentMin(String v) { _formValues.put("netDBMaxConcurrentMin", v); }
    /**
     * <p>Record the Override control for the {@code netdb.maxConcurrent} Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setNetDBMaxConcurrentOverride(String v) { _formValues.put("netDBMaxConcurrentOverride", v); }
    /**
     * <p>Record the Step control for the {@code netdb.maxConcurrent} Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setNetDBMaxConcurrentStep(String v) { _formValues.put("netDBMaxConcurrentStep", v); }
    /**
     * <p>Record the Default control for the {@code netdb.searchLimit} Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setNetDBSearchLimitDefault(String v) { _formValues.put("netDBSearchLimitDefault", v); }
    /**
     * <p>Record the Max control for the {@code netdb.searchLimit} Tuner param: the ceiling
     * the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setNetDBSearchLimitMax(String v) { _formValues.put("netDBSearchLimitMax", v); }
    /**
     * <p>Record the Min control for the {@code netdb.searchLimit} Tuner param: the floor
     * the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setNetDBSearchLimitMin(String v) { _formValues.put("netDBSearchLimitMin", v); }
    /**
     * <p>Record the Override control for the {@code netdb.searchLimit} Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setNetDBSearchLimitOverride(String v) { _formValues.put("netDBSearchLimitOverride", v); }
    /**
     * <p>Record the Step control for the {@code netdb.searchLimit} Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setNetDBSearchLimitStep(String v) { _formValues.put("netDBSearchLimitStep", v); }
    /**
     * <p>Record the Default control for the {@code netdb.singleSearchTime} Tuner param:
     * the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setNetDBSingleSearchTimeDefault(String v) { _formValues.put("netDBSingleSearchTimeDefault", v); }
    /**
     * <p>Record the Max control for the {@code netdb.singleSearchTime} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setNetDBSingleSearchTimeMax(String v) { _formValues.put("netDBSingleSearchTimeMax", v); }
    /**
     * <p>Record the Min control for the {@code netdb.singleSearchTime} Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setNetDBSingleSearchTimeMin(String v) { _formValues.put("netDBSingleSearchTimeMin", v); }
    /**
     * <p>Record the Override control for the {@code netdb.singleSearchTime} Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setNetDBSingleSearchTimeOverride(String v) { _formValues.put("netDBSingleSearchTimeOverride", v); }
    /**
     * <p>Record the Step control for the {@code netdb.singleSearchTime} Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setNetDBSingleSearchTimeStep(String v) { _formValues.put("netDBSingleSearchTimeStep", v); }
    /**
     * <p>Record the Default control for the {@code ntcp.sendFinisher.queueCapacity} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setNtcpQueueCapacityDefault(String v) { _formValues.put("ntcpQueueCapacityDefault", v); }
    /**
     * <p>Record the Max control for the {@code ntcp.sendFinisher.queueCapacity} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setNtcpQueueCapacityMax(String v) { _formValues.put("ntcpQueueCapacityMax", v); }
    /**
     * <p>Record the Min control for the {@code ntcp.sendFinisher.queueCapacity} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setNtcpQueueCapacityMin(String v) { _formValues.put("ntcpQueueCapacityMin", v); }
    /**
     * <p>Record the Override control for the {@code ntcp.sendFinisher.queueCapacity} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setNtcpQueueCapacityOverride(String v) { _formValues.put("ntcpQueueCapacityOverride", v); }
    /**
     * <p>Record the Step control for the {@code ntcp.sendFinisher.queueCapacity} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setNtcpQueueCapacityStep(String v) { _formValues.put("ntcpQueueCapacityStep", v); }
    /**
     * <p>Record the Default control for the {@code ntcp.sendFinisher.threads} Tuner param:
     * the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setNtcpThreadsDefault(String v) { _formValues.put("ntcpThreadsDefault", v); }
    /**
     * <p>Record the Max control for the {@code ntcp.sendFinisher.threads} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setNtcpThreadsMax(String v) { _formValues.put("ntcpThreadsMax", v); }
    /**
     * <p>Record the Min control for the {@code ntcp.sendFinisher.threads} Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setNtcpThreadsMin(String v) { _formValues.put("ntcpThreadsMin", v); }
    /**
     * <p>Record the Override control for the {@code ntcp.sendFinisher.threads} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setNtcpThreadsOverride(String v) { _formValues.put("ntcpThreadsOverride", v); }
    /**
     * <p>Record the Step control for the {@code ntcp.sendFinisher.threads} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setNtcpThreadsStep(String v) { _formValues.put("ntcpThreadsStep", v); }
    /**
     * <p>Record the Default control for the MAX_OB_ESTABLISH_TIME Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setObEstablishTimeDefault(String v) { _formValues.put("obEstablishTimeDefault", v); }
    /**
     * <p>Record the Max control for the MAX_OB_ESTABLISH_TIME Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setObEstablishTimeMax(String v) { _formValues.put("obEstablishTimeMax", v); }
    /**
     * <p>Record the Min control for the MAX_OB_ESTABLISH_TIME Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setObEstablishTimeMin(String v) { _formValues.put("obEstablishTimeMin", v); }
    /**
     * <p>Record the Override control for the MAX_OB_ESTABLISH_TIME Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setObEstablishTimeOverride(String v) { _formValues.put("obEstablishTimeOverride", v); }
    /**
     * <p>Record the Step control for the MAX_OB_ESTABLISH_TIME Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setObEstablishTimeStep(String v) { _formValues.put("obEstablishTimeStep", v); }
    /**
     * <p>Record the Default control for the MAX_OB_MSGS_PER_PUMP Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setObMsgsPerPumpDefault(String v) { _formValues.put("obMsgsPerPumpDefault", v); }
    /**
     * <p>Record the Max control for the MAX_OB_MSGS_PER_PUMP Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setObMsgsPerPumpMax(String v) { _formValues.put("obMsgsPerPumpMax", v); }
    /**
     * <p>Record the Min control for the MAX_OB_MSGS_PER_PUMP Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setObMsgsPerPumpMin(String v) { _formValues.put("obMsgsPerPumpMin", v); }
    /**
     * <p>Record the Override control for the MAX_OB_MSGS_PER_PUMP Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setObMsgsPerPumpOverride(String v) { _formValues.put("obMsgsPerPumpOverride", v); }
    /**
     * <p>Record the Step control for the MAX_OB_MSGS_PER_PUMP Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setObMsgsPerPumpStep(String v) { _formValues.put("obMsgsPerPumpStep", v); }
    /**
     * <p>Record the Default control for the PASSIVE_FLUSH_DELAY Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setPassiveFlushDelayDefault(String v) { _formValues.put("passiveFlushDelayDefault", v); }
    /**
     * <p>Record the Max control for the PASSIVE_FLUSH_DELAY Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setPassiveFlushDelayMax(String v) { _formValues.put("passiveFlushDelayMax", v); }
    /**
     * <p>Record the Min control for the PASSIVE_FLUSH_DELAY Tuner param: the floor
     * the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setPassiveFlushDelayMin(String v) { _formValues.put("passiveFlushDelayMin", v); }
    /**
     * <p>Record the Override control for the PASSIVE_FLUSH_DELAY Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setPassiveFlushDelayOverride(String v) { _formValues.put("passiveFlushDelayOverride", v); }
    /**
     * <p>Record the Step control for the PASSIVE_FLUSH_DELAY Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setPassiveFlushDelayStep(String v) { _formValues.put("passiveFlushDelayStep", v); }
    /**
     * <p>Record the Default control for the {@code router.peerOutboundQueueSize} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setPeerOutboundQueueDefault(String v) { _formValues.put("peerOutboundQueueDefault", v); }
    /**
     * <p>Record the Max control for the {@code router.peerOutboundQueueSize} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setPeerOutboundQueueMax(String v) { _formValues.put("peerOutboundQueueMax", v); }
    /**
     * <p>Record the Min control for the {@code router.peerOutboundQueueSize} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setPeerOutboundQueueMin(String v) { _formValues.put("peerOutboundQueueMin", v); }
    /**
     * <p>Record the Override control for the {@code router.peerOutboundQueueSize} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setPeerOutboundQueueOverride(String v) { _formValues.put("peerOutboundQueueOverride", v); }
    /**
     * <p>Record the Step control for the {@code router.peerOutboundQueueSize} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setPeerOutboundQueueStep(String v) { _formValues.put("peerOutboundQueueStep", v); }
    /**
     * <p>Record the Default control for the {@code router.tunnel.perTunnelBweDivisor}
     * Tuner param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setPerTunnelBweDivisorDefault(String v) { _formValues.put("perTunnelBweDivisorDefault", v); }
    /**
     * <p>Record the Max control for the {@code router.tunnel.perTunnelBweDivisor} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setPerTunnelBweDivisorMax(String v) { _formValues.put("perTunnelBweDivisorMax", v); }
    /**
     * <p>Record the Min control for the {@code router.tunnel.perTunnelBweDivisor} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setPerTunnelBweDivisorMin(String v) { _formValues.put("perTunnelBweDivisorMin", v); }
    /**
     * <p>Record the Override control for the {@code router.tunnel.perTunnelBweDivisor}
     * Tuner param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setPerTunnelBweDivisorOverride(String v) { _formValues.put("perTunnelBweDivisorOverride", v); }
    /**
     * <p>Record the Step control for the {@code router.tunnel.perTunnelBweDivisor} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setPerTunnelBweDivisorStep(String v) { _formValues.put("perTunnelBweDivisorStep", v); }
    /**
     * <p>Record the Default control for the REPLENISH_FREQUENCY Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setReplenishFrequencyDefault(String v) { _formValues.put("replenishFrequencyDefault", v); }
    /**
     * <p>Record the Max control for the REPLENISH_FREQUENCY Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setReplenishFrequencyMax(String v) { _formValues.put("replenishFrequencyMax", v); }
    /**
     * <p>Record the Min control for the REPLENISH_FREQUENCY Tuner param: the floor
     * the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setReplenishFrequencyMin(String v) { _formValues.put("replenishFrequencyMin", v); }
    /**
     * <p>Record the Override control for the REPLENISH_FREQUENCY Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setReplenishFrequencyOverride(String v) { _formValues.put("replenishFrequencyOverride", v); }
    /**
     * <p>Record the Step control for the REPLENISH_FREQUENCY Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setReplenishFrequencyStep(String v) { _formValues.put("replenishFrequencyStep", v); }
    /**
     * <p>Record the Default control for the REQUEUE_TIME Tuner param: the default
     * the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setRequeueTimeDefault(String v) { _formValues.put("requeueTimeDefault", v); }
    /**
     * <p>Record the Max control for the REQUEUE_TIME Tuner param: the ceiling the
     * auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setRequeueTimeMax(String v) { _formValues.put("requeueTimeMax", v); }
    /**
     * <p>Record the Min control for the REQUEUE_TIME Tuner param: the floor the
     * auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setRequeueTimeMin(String v) { _formValues.put("requeueTimeMin", v); }
    /**
     * <p>Record the Override control for the REQUEUE_TIME Tuner param: negative
     * resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setRequeueTimeOverride(String v) { _formValues.put("requeueTimeOverride", v); }
    /**
     * <p>Record the Step control for the REQUEUE_TIME Tuner param: the largest
     * change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setRequeueTimeStep(String v) { _formValues.put("requeueTimeStep", v); }
    /**
     * <p>Record the Default control for the SELECTOR_LOOP_DELAY Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setSelectorLoopDelayDefault(String v) { _formValues.put("selectorLoopDelayDefault", v); }
    /**
     * <p>Record the Max control for the SELECTOR_LOOP_DELAY Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setSelectorLoopDelayMax(String v) { _formValues.put("selectorLoopDelayMax", v); }
    /**
     * <p>Record the Min control for the SELECTOR_LOOP_DELAY Tuner param: the floor
     * the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setSelectorLoopDelayMin(String v) { _formValues.put("selectorLoopDelayMin", v); }
    /**
     * <p>Record the Override control for the SELECTOR_LOOP_DELAY Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setSelectorLoopDelayOverride(String v) { _formValues.put("selectorLoopDelayOverride", v); }
    /**
     * <p>Record the Step control for the SELECTOR_LOOP_DELAY Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setSelectorLoopDelayStep(String v) { _formValues.put("selectorLoopDelayStep", v); }
    /**
     * <p>Record the Default control for the
     * {@code i2p.streaming.slowStartGrowthRateFactor} Tuner param: the default the
     * auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setSlowStartGrowthDefault(String v) { _formValues.put("slowStartGrowthDefault", v); }
    /**
     * <p>Record the Override control for the
     * {@code i2p.streaming.slowStartGrowthRateFactor} Tuner param: negative resumes
     * auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setSlowStartGrowthOverride(String v) { _formValues.put("slowStartGrowthOverride", v); }
    /**
     * <p>Record the Default control for the {@code i2ptunnel.serverHandler.threads} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setThreadsDefault(String v) { _formValues.put("threadsDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2ptunnel.serverHandler.threads} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setThreadsMax(String v) { _formValues.put("threadsMax", v); }
    /**
     * <p>Record the Min control for the {@code i2ptunnel.serverHandler.threads} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setThreadsMin(String v) { _formValues.put("threadsMin", v); }
    /**
     * <p>Record the Override control for the {@code i2ptunnel.serverHandler.threads} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setThreadsOverride(String v) { _formValues.put("threadsOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2ptunnel.serverHandler.threads} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setThreadsStep(String v) { _formValues.put("threadsStep", v); }
    /**
     * <p>Record the Default control for the {@code i2ptunnel.serverHandler.queueCapacity}
     * Tuner param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setServerBacklogQueueDefault(String v) { _formValues.put("serverBacklogQueueDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2ptunnel.serverHandler.queueCapacity}
     * Tuner param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setServerBacklogQueueMax(String v) { _formValues.put("serverBacklogQueueMax", v); }
    /**
     * <p>Record the Min control for the {@code i2ptunnel.serverHandler.queueCapacity}
     * Tuner param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setServerBacklogQueueMin(String v) { _formValues.put("serverBacklogQueueMin", v); }
    /**
     * <p>Record the Override control for the {@code i2ptunnel.serverHandler.queueCapacity}
     * Tuner param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setServerBacklogQueueOverride(String v) { _formValues.put("serverBacklogQueueOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2ptunnel.serverHandler.queueCapacity}
     * Tuner param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setServerBacklogQueueStep(String v) { _formValues.put("serverBacklogQueueStep", v); }
    /**
     * <p>Record the Default control for the {@code i2ptunnel.server.threads} Tuner param:
     * the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setServerThreadsDefault(String v) { _formValues.put("serverThreadsDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2ptunnel.server.threads} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setServerThreadsMax(String v) { _formValues.put("serverThreadsMax", v); }
    /**
     * <p>Record the Min control for the {@code i2ptunnel.server.threads} Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setServerThreadsMin(String v) { _formValues.put("serverThreadsMin", v); }
    /**
     * <p>Record the Override control for the {@code i2ptunnel.server.threads} Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setServerThreadsOverride(String v) { _formValues.put("serverThreadsOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2ptunnel.server.threads} Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setServerThreadsStep(String v) { _formValues.put("serverThreadsStep", v); }
    /**
     * <p>Record the Default control for the {@code router.throttleRejectExponent} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setThrottleRejectExponentDefault(String v) { _formValues.put("throttleRejectExponentDefault", v); }
    /**
     * <p>Record the Max control for the {@code router.throttleRejectExponent} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setThrottleRejectExponentMax(String v) { _formValues.put("throttleRejectExponentMax", v); }
    /**
     * <p>Record the Min control for the {@code router.throttleRejectExponent} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setThrottleRejectExponentMin(String v) { _formValues.put("throttleRejectExponentMin", v); }
    /**
     * <p>Record the Override control for the {@code router.throttleRejectExponent} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setThrottleRejectExponentOverride(String v) { _formValues.put("throttleRejectExponentOverride", v); }
    /**
     * <p>Record the Step control for the {@code router.throttleRejectExponent} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setThrottleRejectExponentStep(String v) { _formValues.put("throttleRejectExponentStep", v); }
    /**
     * <p>Record the Default control for the {@code router.transitThrottleFactor} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setTransitThrottleFactorDefault(String v) { _formValues.put("transitThrottleFactorDefault", v); }
    /**
     * <p>Record the Max control for the {@code router.transitThrottleFactor} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setTransitThrottleFactorMax(String v) { _formValues.put("transitThrottleFactorMax", v); }
    /**
     * <p>Record the Min control for the {@code router.transitThrottleFactor} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setTransitThrottleFactorMin(String v) { _formValues.put("transitThrottleFactorMin", v); }
    /**
     * <p>Record the Override control for the {@code router.transitThrottleFactor} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setTransitThrottleFactorOverride(String v) { _formValues.put("transitThrottleFactorOverride", v); }
    /**
     * <p>Record the Step control for the {@code router.transitThrottleFactor} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setTransitThrottleFactorStep(String v) { _formValues.put("transitThrottleFactorStep", v); }
    /**
     * <p>Record the Default control for the {@code router.tunnelGrowthFactor} Tuner param:
     * the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setTunnelGrowthFactorDefault(String v) { _formValues.put("tunnelGrowthFactorDefault", v); }
    /**
     * <p>Record the Max control for the {@code router.tunnelGrowthFactor} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setTunnelGrowthFactorMax(String v) { _formValues.put("tunnelGrowthFactorMax", v); }
    /**
     * <p>Record the Min control for the {@code router.tunnelGrowthFactor} Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setTunnelGrowthFactorMin(String v) { _formValues.put("tunnelGrowthFactorMin", v); }
    /**
     * <p>Record the Override control for the {@code router.tunnelGrowthFactor} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setTunnelGrowthFactorOverride(String v) { _formValues.put("tunnelGrowthFactorOverride", v); }
    /**
     * <p>Record the Step control for the {@code router.tunnelGrowthFactor} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setTunnelGrowthFactorStep(String v) { _formValues.put("tunnelGrowthFactorStep", v); }
    /**
     * <p>Record the Default control for the {@code udp.packetHandler.maxThreads} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setUdpHandlerThreadsDefault(String v) { _formValues.put("udpHandlerThreadsDefault", v); }
    /**
     * <p>Record the Max control for the {@code udp.packetHandler.maxThreads} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setUdpHandlerThreadsMax(String v) { _formValues.put("udpHandlerThreadsMax", v); }
    /**
     * <p>Record the Min control for the {@code udp.packetHandler.maxThreads} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setUdpHandlerThreadsMin(String v) { _formValues.put("udpHandlerThreadsMin", v); }
    /**
     * <p>Record the Override control for the {@code udp.packetHandler.maxThreads} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setUdpHandlerThreadsOverride(String v) { _formValues.put("udpHandlerThreadsOverride", v); }
    /**
     * <p>Record the Step control for the {@code udp.packetHandler.maxThreads} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setUdpHandlerThreadsStep(String v) { _formValues.put("udpHandlerThreadsStep", v); }
    /**
     * <p>Record the Default control for the WESTWOOD_DECAY_FACTOR Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setWestwoodDecayFactorDefault(String v) { _formValues.put("westwoodDecayFactorDefault", v); }
    /**
     * <p>Record the Max control for the WESTWOOD_DECAY_FACTOR Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setWestwoodDecayFactorMax(String v) { _formValues.put("westwoodDecayFactorMax", v); }
    /**
     * <p>Record the Min control for the WESTWOOD_DECAY_FACTOR Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setWestwoodDecayFactorMin(String v) { _formValues.put("westwoodDecayFactorMin", v); }
    /**
     * <p>Record the Override control for the WESTWOOD_DECAY_FACTOR Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setWestwoodDecayFactorOverride(String v) { _formValues.put("westwoodDecayFactorOverride", v); }
    /**
     * <p>Record the Step control for the WESTWOOD_DECAY_FACTOR Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setWestwoodDecayFactorStep(String v) { _formValues.put("westwoodDecayFactorStep", v); }
    /**
     * <p>Record the Default control for the CLIENT_WRITER_QUEUE_SIZE Tuner param:
     * the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setWriterQueueSizeDefault(String v) { _formValues.put("writerQueueSizeDefault", v); }
    /**
     * <p>Record the Max control for the CLIENT_WRITER_QUEUE_SIZE Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setWriterQueueSizeMax(String v) { _formValues.put("writerQueueSizeMax", v); }
    /**
     * <p>Record the Min control for the CLIENT_WRITER_QUEUE_SIZE Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setWriterQueueSizeMin(String v) { _formValues.put("writerQueueSizeMin", v); }
    /**
     * <p>Record the Override control for the CLIENT_WRITER_QUEUE_SIZE Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setWriterQueueSizeOverride(String v) { _formValues.put("writerQueueSizeOverride", v); }
    /**
     * <p>Record the Step control for the CLIENT_WRITER_QUEUE_SIZE Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setWriterQueueSizeStep(String v) { _formValues.put("writerQueueSizeStep", v); }
    /**
     * <p>Record the Default control for the {@code crypto.x25519.precalcMin} Tuner param:
     * the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setXdhPreCalcMinDefault(String v) { _formValues.put("xdhPreCalcMinDefault", v); }
    /**
     * <p>Record the Max control for the {@code crypto.x25519.precalcMin} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setXdhPreCalcMinMax(String v) { _formValues.put("xdhPreCalcMinMax", v); }
    /**
     * <p>Record the Min control for the {@code crypto.x25519.precalcMin} Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setXdhPreCalcMinMin(String v) { _formValues.put("xdhPreCalcMinMin", v); }
    /**
     * <p>Record the Override control for the {@code crypto.x25519.precalcMin} Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setXdhPreCalcMinOverride(String v) { _formValues.put("xdhPreCalcMinOverride", v); }
    /**
     * <p>Record the Step control for the {@code crypto.x25519.precalcMin} Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setXdhPreCalcMinStep(String v) { _formValues.put("xdhPreCalcMinStep", v); }

    /**
     * <p>Record the Default control for the CONNECT_TIMEOUT_MULTIPLIER Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setConnectTimeoutMultiplierDefault(String v) { _formValues.put("connectTimeoutMultiplierDefault", v); }
    /**
     * <p>Record the Max control for the CONNECT_TIMEOUT_MULTIPLIER Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setConnectTimeoutMultiplierMax(String v) { _formValues.put("connectTimeoutMultiplierMax", v); }
    /**
     * <p>Record the Min control for the CONNECT_TIMEOUT_MULTIPLIER Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setConnectTimeoutMultiplierMin(String v) { _formValues.put("connectTimeoutMultiplierMin", v); }
    /**
     * <p>Record the Override control for the CONNECT_TIMEOUT_MULTIPLIER Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setConnectTimeoutMultiplierOverride(String v) { _formValues.put("connectTimeoutMultiplierOverride", v); }
    /**
     * <p>Record the Step control for the CONNECT_TIMEOUT_MULTIPLIER Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setConnectTimeoutMultiplierStep(String v) { _formValues.put("connectTimeoutMultiplierStep", v); }
    /**
     * <p>Record the Default control for the {@code i2cp.internalQueueSize} Tuner param:
     * the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2cpInternalqueuesizeDefault(String v) { _formValues.put("i2cpInternalqueuesizeDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2cp.internalQueueSize} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2cpInternalqueuesizeMax(String v) { _formValues.put("i2cpInternalqueuesizeMax", v); }
    /**
     * <p>Record the Min control for the {@code i2cp.internalQueueSize} Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2cpInternalqueuesizeMin(String v) { _formValues.put("i2cpInternalqueuesizeMin", v); }
    /**
     * <p>Record the Override control for the {@code i2cp.internalQueueSize} Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2cpInternalqueuesizeOverride(String v) { _formValues.put("i2cpInternalqueuesizeOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2cp.internalQueueSize} Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2cpInternalqueuesizeStep(String v) { _formValues.put("i2cpInternalqueuesizeStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.router.handlerThreadPriority} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pRouterHandlerthreadpriorityDefault(String v) { _formValues.put("i2pRouterHandlerthreadpriorityDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.router.handlerThreadPriority} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pRouterHandlerthreadpriorityMax(String v) { _formValues.put("i2pRouterHandlerthreadpriorityMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.router.handlerThreadPriority} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pRouterHandlerthreadpriorityMin(String v) { _formValues.put("i2pRouterHandlerthreadpriorityMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.router.handlerThreadPriority}
     * Tuner param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pRouterHandlerthreadpriorityOverride(String v) { _formValues.put("i2pRouterHandlerthreadpriorityOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.router.handlerThreadPriority} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pRouterHandlerthreadpriorityStep(String v) { _formValues.put("i2pRouterHandlerthreadpriorityStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.router.maxDispatchAge} Tuner param:
     * the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pRouterMaxdispatchageDefault(String v) { _formValues.put("i2pRouterMaxdispatchageDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.router.maxDispatchAge} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pRouterMaxdispatchageMax(String v) { _formValues.put("i2pRouterMaxdispatchageMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.router.maxDispatchAge} Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pRouterMaxdispatchageMin(String v) { _formValues.put("i2pRouterMaxdispatchageMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.router.maxDispatchAge} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pRouterMaxdispatchageOverride(String v) { _formValues.put("i2pRouterMaxdispatchageOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.router.maxDispatchAge} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pRouterMaxdispatchageStep(String v) { _formValues.put("i2pRouterMaxdispatchageStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.streaming.inactivityTimeout} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pStreamingInactivitytimeoutDefault(String v) { _formValues.put("i2pStreamingInactivitytimeoutDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.streaming.inactivityTimeout} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pStreamingInactivitytimeoutMax(String v) { _formValues.put("i2pStreamingInactivitytimeoutMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.streaming.inactivityTimeout} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pStreamingInactivitytimeoutMin(String v) { _formValues.put("i2pStreamingInactivitytimeoutMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.streaming.inactivityTimeout} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pStreamingInactivitytimeoutOverride(String v) { _formValues.put("i2pStreamingInactivitytimeoutOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.streaming.inactivityTimeout} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pStreamingInactivitytimeoutStep(String v) { _formValues.put("i2pStreamingInactivitytimeoutStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.streaming.maxSynResends} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pStreamingMaxsynresendsDefault(String v) { _formValues.put("i2pStreamingMaxsynresendsDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.streaming.maxSynResends} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pStreamingMaxsynresendsMax(String v) { _formValues.put("i2pStreamingMaxsynresendsMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.streaming.maxSynResends} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pStreamingMaxsynresendsMin(String v) { _formValues.put("i2pStreamingMaxsynresendsMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.streaming.maxSynResends} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pStreamingMaxsynresendsOverride(String v) { _formValues.put("i2pStreamingMaxsynresendsOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.streaming.maxSynResends} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pStreamingMaxsynresendsStep(String v) { _formValues.put("i2pStreamingMaxsynresendsStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.streaming.maxWindowSize} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pStreamingMaxwindowsizeDefault(String v) { _formValues.put("i2pStreamingMaxwindowsizeDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.streaming.maxWindowSize} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pStreamingMaxwindowsizeMax(String v) { _formValues.put("i2pStreamingMaxwindowsizeMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.streaming.maxWindowSize} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pStreamingMaxwindowsizeMin(String v) { _formValues.put("i2pStreamingMaxwindowsizeMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.streaming.maxWindowSize} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pStreamingMaxwindowsizeOverride(String v) { _formValues.put("i2pStreamingMaxwindowsizeOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.streaming.maxWindowSize} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pStreamingMaxwindowsizeStep(String v) { _formValues.put("i2pStreamingMaxwindowsizeStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.streaming.minPacingRate} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pStreamingMinpacingrateDefault(String v) { _formValues.put("i2pStreamingMinpacingrateDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.streaming.minPacingRate} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pStreamingMinpacingrateMax(String v) { _formValues.put("i2pStreamingMinpacingrateMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.streaming.minPacingRate} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pStreamingMinpacingrateMin(String v) { _formValues.put("i2pStreamingMinpacingrateMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.streaming.minPacingRate} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pStreamingMinpacingrateOverride(String v) { _formValues.put("i2pStreamingMinpacingrateOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.streaming.minPacingRate} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pStreamingMinpacingrateStep(String v) { _formValues.put("i2pStreamingMinpacingrateStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.streaming.rtoMultiplier} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pStreamingRtomultiplierDefault(String v) { _formValues.put("i2pStreamingRtomultiplierDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.streaming.rtoMultiplier} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pStreamingRtomultiplierMax(String v) { _formValues.put("i2pStreamingRtomultiplierMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.streaming.rtoMultiplier} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pStreamingRtomultiplierMin(String v) { _formValues.put("i2pStreamingRtomultiplierMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.streaming.rtoMultiplier} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pStreamingRtomultiplierOverride(String v) { _formValues.put("i2pStreamingRtomultiplierOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.streaming.rtoMultiplier} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pStreamingRtomultiplierStep(String v) { _formValues.put("i2pStreamingRtomultiplierStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.tunnel.build.maxLookupLimit} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelBuildMaxlookuplimitDefault(String v) { _formValues.put("i2pTunnelBuildMaxlookuplimitDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.tunnel.build.maxLookupLimit} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelBuildMaxlookuplimitMax(String v) { _formValues.put("i2pTunnelBuildMaxlookuplimitMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.tunnel.build.maxLookupLimit} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelBuildMaxlookuplimitMin(String v) { _formValues.put("i2pTunnelBuildMaxlookuplimitMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.tunnel.build.maxLookupLimit} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelBuildMaxlookuplimitOverride(String v) { _formValues.put("i2pTunnelBuildMaxlookuplimitOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.tunnel.build.maxLookupLimit} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelBuildMaxlookuplimitStep(String v) { _formValues.put("i2pTunnelBuildMaxlookuplimitStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.tunnel.build.percentLookupLimit}
     * Tuner param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelBuildPercentlookuplimitDefault(String v) { _formValues.put("i2pTunnelBuildPercentlookuplimitDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.tunnel.build.percentLookupLimit} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelBuildPercentlookuplimitMax(String v) { _formValues.put("i2pTunnelBuildPercentlookuplimitMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.tunnel.build.percentLookupLimit} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelBuildPercentlookuplimitMin(String v) { _formValues.put("i2pTunnelBuildPercentlookuplimitMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.tunnel.build.percentLookupLimit}
     * Tuner param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelBuildPercentlookuplimitOverride(String v) { _formValues.put("i2pTunnelBuildPercentlookuplimitOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.tunnel.build.percentLookupLimit} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelBuildPercentlookuplimitStep(String v) { _formValues.put("i2pTunnelBuildPercentlookuplimitStep", v); }
    /**
     * <p>Record the Default control for the
     * {@code i2p.tunnel.participatingThrottle.loadWeight} Tuner param: the default the
     * auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottleLoadweightDefault(String v) { _formValues.put("i2pTunnelParticipatingthrottleLoadweightDefault", v); }
    /**
     * <p>Record the Max control for the
     * {@code i2p.tunnel.participatingThrottle.loadWeight} Tuner param: the ceiling the
     * auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottleLoadweightMax(String v) { _formValues.put("i2pTunnelParticipatingthrottleLoadweightMax", v); }
    /**
     * <p>Record the Min control for the
     * {@code i2p.tunnel.participatingThrottle.loadWeight} Tuner param: the floor the
     * auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottleLoadweightMin(String v) { _formValues.put("i2pTunnelParticipatingthrottleLoadweightMin", v); }
    /**
     * <p>Record the Override control for the
     * {@code i2p.tunnel.participatingThrottle.loadWeight} Tuner param: negative resumes
     * auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelParticipatingthrottleLoadweightOverride(String v) { _formValues.put("i2pTunnelParticipatingthrottleLoadweightOverride", v); }
    /**
     * <p>Record the Step control for the
     * {@code i2p.tunnel.participatingThrottle.loadWeight} Tuner param: the largest
     * change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottleLoadweightStep(String v) { _formValues.put("i2pTunnelParticipatingthrottleLoadweightStep", v); }
    /**
     * <p>Record the Default control for the
     * {@code i2p.tunnel.participatingThrottle.maxLimit} Tuner param: the default the
     * auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottleMaxlimitDefault(String v) { _formValues.put("i2pTunnelParticipatingthrottleMaxlimitDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.tunnel.participatingThrottle.maxLimit}
     * Tuner param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottleMaxlimitMax(String v) { _formValues.put("i2pTunnelParticipatingthrottleMaxlimitMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.tunnel.participatingThrottle.maxLimit}
     * Tuner param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottleMaxlimitMin(String v) { _formValues.put("i2pTunnelParticipatingthrottleMaxlimitMin", v); }
    /**
     * <p>Record the Override control for the
     * {@code i2p.tunnel.participatingThrottle.maxLimit} Tuner param: negative resumes
     * auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelParticipatingthrottleMaxlimitOverride(String v) { _formValues.put("i2pTunnelParticipatingthrottleMaxlimitOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.tunnel.participatingThrottle.maxLimit}
     * Tuner param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottleMaxlimitStep(String v) { _formValues.put("i2pTunnelParticipatingthrottleMaxlimitStep", v); }
    /**
     * <p>Record the Default control for the
     * {@code i2p.tunnel.participatingThrottle.minLimit} Tuner param: the default the
     * auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottleMinlimitDefault(String v) { _formValues.put("i2pTunnelParticipatingthrottleMinlimitDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.tunnel.participatingThrottle.minLimit}
     * Tuner param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottleMinlimitMax(String v) { _formValues.put("i2pTunnelParticipatingthrottleMinlimitMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.tunnel.participatingThrottle.minLimit}
     * Tuner param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottleMinlimitMin(String v) { _formValues.put("i2pTunnelParticipatingthrottleMinlimitMin", v); }
    /**
     * <p>Record the Override control for the
     * {@code i2p.tunnel.participatingThrottle.minLimit} Tuner param: negative resumes
     * auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelParticipatingthrottleMinlimitOverride(String v) { _formValues.put("i2pTunnelParticipatingthrottleMinlimitOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.tunnel.participatingThrottle.minLimit}
     * Tuner param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottleMinlimitStep(String v) { _formValues.put("i2pTunnelParticipatingthrottleMinlimitStep", v); }
    /**
     * <p>Record the Default control for the
     * {@code i2p.tunnel.participatingThrottle.percentLimit} Tuner param: the default
     * the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottlePercentlimitDefault(String v) { _formValues.put("i2pTunnelParticipatingthrottlePercentlimitDefault", v); }
    /**
     * <p>Record the Max control for the
     * {@code i2p.tunnel.participatingThrottle.percentLimit} Tuner param: the ceiling
     * the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottlePercentlimitMax(String v) { _formValues.put("i2pTunnelParticipatingthrottlePercentlimitMax", v); }
    /**
     * <p>Record the Min control for the
     * {@code i2p.tunnel.participatingThrottle.percentLimit} Tuner param: the floor the
     * auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottlePercentlimitMin(String v) { _formValues.put("i2pTunnelParticipatingthrottlePercentlimitMin", v); }
    /**
     * <p>Record the Override control for the
     * {@code i2p.tunnel.participatingThrottle.percentLimit} Tuner param: negative
     * resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelParticipatingthrottlePercentlimitOverride(String v) { _formValues.put("i2pTunnelParticipatingthrottlePercentlimitOverride", v); }
    /**
     * <p>Record the Step control for the
     * {@code i2p.tunnel.participatingThrottle.percentLimit} Tuner param: the largest
     * change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottlePercentlimitStep(String v) { _formValues.put("i2pTunnelParticipatingthrottlePercentlimitStep", v); }
    /**
     * <p>Record the Default control for the
     * {@code i2p.tunnel.participatingThrottle.rejectSteepness} Tuner param: the default
     * the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottleRejectsteepnessDefault(String v) { _formValues.put("i2pTunnelParticipatingthrottleRejectsteepnessDefault", v); }
    /**
     * <p>Record the Max control for the
     * {@code i2p.tunnel.participatingThrottle.rejectSteepness} Tuner param: the ceiling
     * the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottleRejectsteepnessMax(String v) { _formValues.put("i2pTunnelParticipatingthrottleRejectsteepnessMax", v); }
    /**
     * <p>Record the Min control for the
     * {@code i2p.tunnel.participatingThrottle.rejectSteepness} Tuner param: the floor
     * the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottleRejectsteepnessMin(String v) { _formValues.put("i2pTunnelParticipatingthrottleRejectsteepnessMin", v); }
    /**
     * <p>Record the Override control for the
     * {@code i2p.tunnel.participatingThrottle.rejectSteepness} Tuner param: negative
     * resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelParticipatingthrottleRejectsteepnessOverride(String v) { _formValues.put("i2pTunnelParticipatingthrottleRejectsteepnessOverride", v); }
    /**
     * <p>Record the Step control for the
     * {@code i2p.tunnel.participatingThrottle.rejectSteepness} Tuner param: the largest
     * change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottleRejectsteepnessStep(String v) { _formValues.put("i2pTunnelParticipatingthrottleRejectsteepnessStep", v); }
    /**
     * <p>Record the Default control for the
     * {@code i2p.tunnel.participatingThrottle.rejectThreshold} Tuner param: the default
     * the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottleRejectthresholdDefault(String v) { _formValues.put("i2pTunnelParticipatingthrottleRejectthresholdDefault", v); }
    /**
     * <p>Record the Max control for the
     * {@code i2p.tunnel.participatingThrottle.rejectThreshold} Tuner param: the ceiling
     * the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottleRejectthresholdMax(String v) { _formValues.put("i2pTunnelParticipatingthrottleRejectthresholdMax", v); }
    /**
     * <p>Record the Min control for the
     * {@code i2p.tunnel.participatingThrottle.rejectThreshold} Tuner param: the floor
     * the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottleRejectthresholdMin(String v) { _formValues.put("i2pTunnelParticipatingthrottleRejectthresholdMin", v); }
    /**
     * <p>Record the Override control for the
     * {@code i2p.tunnel.participatingThrottle.rejectThreshold} Tuner param: negative
     * resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelParticipatingthrottleRejectthresholdOverride(String v) { _formValues.put("i2pTunnelParticipatingthrottleRejectthresholdOverride", v); }
    /**
     * <p>Record the Step control for the
     * {@code i2p.tunnel.participatingThrottle.rejectThreshold} Tuner param: the largest
     * change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelParticipatingthrottleRejectthresholdStep(String v) { _formValues.put("i2pTunnelParticipatingthrottleRejectthresholdStep", v); }
    /**
     * <p>Record the Default control for the
     * {@code i2p.tunnel.requestThrottle.burst1sThreshold} Tuner param: the default the
     * auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleBurst1sthresholdDefault(String v) { _formValues.put("i2pTunnelRequestthrottleBurst1sthresholdDefault", v); }
    /**
     * <p>Record the Max control for the
     * {@code i2p.tunnel.requestThrottle.burst1sThreshold} Tuner param: the ceiling the
     * auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleBurst1sthresholdMax(String v) { _formValues.put("i2pTunnelRequestthrottleBurst1sthresholdMax", v); }
    /**
     * <p>Record the Min control for the
     * {@code i2p.tunnel.requestThrottle.burst1sThreshold} Tuner param: the floor the
     * auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleBurst1sthresholdMin(String v) { _formValues.put("i2pTunnelRequestthrottleBurst1sthresholdMin", v); }
    /**
     * <p>Record the Override control for the
     * {@code i2p.tunnel.requestThrottle.burst1sThreshold} Tuner param: negative resumes
     * auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelRequestthrottleBurst1sthresholdOverride(String v) { _formValues.put("i2pTunnelRequestthrottleBurst1sthresholdOverride", v); }
    /**
     * <p>Record the Step control for the
     * {@code i2p.tunnel.requestThrottle.burst1sThreshold} Tuner param: the largest
     * change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleBurst1sthresholdStep(String v) { _formValues.put("i2pTunnelRequestthrottleBurst1sthresholdStep", v); }
    /**
     * <p>Record the Default control for the
     * {@code i2p.tunnel.requestThrottle.highLoadCpuPct} Tuner param: the default the
     * auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleHighloadcpupctDefault(String v) { _formValues.put("i2pTunnelRequestthrottleHighloadcpupctDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.tunnel.requestThrottle.highLoadCpuPct}
     * Tuner param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleHighloadcpupctMax(String v) { _formValues.put("i2pTunnelRequestthrottleHighloadcpupctMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.tunnel.requestThrottle.highLoadCpuPct}
     * Tuner param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleHighloadcpupctMin(String v) { _formValues.put("i2pTunnelRequestthrottleHighloadcpupctMin", v); }
    /**
     * <p>Record the Override control for the
     * {@code i2p.tunnel.requestThrottle.highLoadCpuPct} Tuner param: negative resumes
     * auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelRequestthrottleHighloadcpupctOverride(String v) { _formValues.put("i2pTunnelRequestthrottleHighloadcpupctOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.tunnel.requestThrottle.highLoadCpuPct}
     * Tuner param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleHighloadcpupctStep(String v) { _formValues.put("i2pTunnelRequestthrottleHighloadcpupctStep", v); }
    /**
     * <p>Record the Default control for the
     * {@code i2p.tunnel.requestThrottle.highLoadLagMs} Tuner param: the default the
     * auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleHighloadlagmsDefault(String v) { _formValues.put("i2pTunnelRequestthrottleHighloadlagmsDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.tunnel.requestThrottle.highLoadLagMs}
     * Tuner param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleHighloadlagmsMax(String v) { _formValues.put("i2pTunnelRequestthrottleHighloadlagmsMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.tunnel.requestThrottle.highLoadLagMs}
     * Tuner param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleHighloadlagmsMin(String v) { _formValues.put("i2pTunnelRequestthrottleHighloadlagmsMin", v); }
    /**
     * <p>Record the Override control for the
     * {@code i2p.tunnel.requestThrottle.highLoadLagMs} Tuner param: negative resumes
     * auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelRequestthrottleHighloadlagmsOverride(String v) { _formValues.put("i2pTunnelRequestthrottleHighloadlagmsOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.tunnel.requestThrottle.highLoadLagMs}
     * Tuner param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleHighloadlagmsStep(String v) { _formValues.put("i2pTunnelRequestthrottleHighloadlagmsStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.tunnel.requestThrottle.loadWeight}
     * Tuner param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleLoadweightDefault(String v) { _formValues.put("i2pTunnelRequestthrottleLoadweightDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.tunnel.requestThrottle.loadWeight}
     * Tuner param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleLoadweightMax(String v) { _formValues.put("i2pTunnelRequestthrottleLoadweightMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.tunnel.requestThrottle.loadWeight}
     * Tuner param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleLoadweightMin(String v) { _formValues.put("i2pTunnelRequestthrottleLoadweightMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.tunnel.requestThrottle.loadWeight}
     * Tuner param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelRequestthrottleLoadweightOverride(String v) { _formValues.put("i2pTunnelRequestthrottleLoadweightOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.tunnel.requestThrottle.loadWeight}
     * Tuner param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleLoadweightStep(String v) { _formValues.put("i2pTunnelRequestthrottleLoadweightStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.tunnel.requestThrottle.maxLimit}
     * Tuner param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleMaxlimitDefault(String v) { _formValues.put("i2pTunnelRequestthrottleMaxlimitDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.tunnel.requestThrottle.maxLimit} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleMaxlimitMax(String v) { _formValues.put("i2pTunnelRequestthrottleMaxlimitMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.tunnel.requestThrottle.maxLimit} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleMaxlimitMin(String v) { _formValues.put("i2pTunnelRequestthrottleMaxlimitMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.tunnel.requestThrottle.maxLimit}
     * Tuner param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelRequestthrottleMaxlimitOverride(String v) { _formValues.put("i2pTunnelRequestthrottleMaxlimitOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.tunnel.requestThrottle.maxLimit} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleMaxlimitStep(String v) { _formValues.put("i2pTunnelRequestthrottleMaxlimitStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.tunnel.requestThrottle.minLimit}
     * Tuner param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleMinlimitDefault(String v) { _formValues.put("i2pTunnelRequestthrottleMinlimitDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.tunnel.requestThrottle.minLimit} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleMinlimitMax(String v) { _formValues.put("i2pTunnelRequestthrottleMinlimitMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.tunnel.requestThrottle.minLimit} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleMinlimitMin(String v) { _formValues.put("i2pTunnelRequestthrottleMinlimitMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.tunnel.requestThrottle.minLimit}
     * Tuner param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelRequestthrottleMinlimitOverride(String v) { _formValues.put("i2pTunnelRequestthrottleMinlimitOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.tunnel.requestThrottle.minLimit} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleMinlimitStep(String v) { _formValues.put("i2pTunnelRequestthrottleMinlimitStep", v); }
    /**
     * <p>Record the Default control for the
     * {@code i2p.tunnel.requestThrottle.moderateLoadCpuPct} Tuner param: the default
     * the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleModerateloadcpupctDefault(String v) { _formValues.put("i2pTunnelRequestthrottleModerateloadcpupctDefault", v); }
    /**
     * <p>Record the Max control for the
     * {@code i2p.tunnel.requestThrottle.moderateLoadCpuPct} Tuner param: the ceiling
     * the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleModerateloadcpupctMax(String v) { _formValues.put("i2pTunnelRequestthrottleModerateloadcpupctMax", v); }
    /**
     * <p>Record the Min control for the
     * {@code i2p.tunnel.requestThrottle.moderateLoadCpuPct} Tuner param: the floor the
     * auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleModerateloadcpupctMin(String v) { _formValues.put("i2pTunnelRequestthrottleModerateloadcpupctMin", v); }
    /**
     * <p>Record the Override control for the
     * {@code i2p.tunnel.requestThrottle.moderateLoadCpuPct} Tuner param: negative
     * resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelRequestthrottleModerateloadcpupctOverride(String v) { _formValues.put("i2pTunnelRequestthrottleModerateloadcpupctOverride", v); }
    /**
     * <p>Record the Step control for the
     * {@code i2p.tunnel.requestThrottle.moderateLoadCpuPct} Tuner param: the largest
     * change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleModerateloadcpupctStep(String v) { _formValues.put("i2pTunnelRequestthrottleModerateloadcpupctStep", v); }
    /**
     * <p>Record the Default control for the
     * {@code i2p.tunnel.requestThrottle.moderateLoadLagMs} Tuner param: the default the
     * auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleModerateloadlagmsDefault(String v) { _formValues.put("i2pTunnelRequestthrottleModerateloadlagmsDefault", v); }
    /**
     * <p>Record the Max control for the
     * {@code i2p.tunnel.requestThrottle.moderateLoadLagMs} Tuner param: the ceiling the
     * auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleModerateloadlagmsMax(String v) { _formValues.put("i2pTunnelRequestthrottleModerateloadlagmsMax", v); }
    /**
     * <p>Record the Min control for the
     * {@code i2p.tunnel.requestThrottle.moderateLoadLagMs} Tuner param: the floor the
     * auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleModerateloadlagmsMin(String v) { _formValues.put("i2pTunnelRequestthrottleModerateloadlagmsMin", v); }
    /**
     * <p>Record the Override control for the
     * {@code i2p.tunnel.requestThrottle.moderateLoadLagMs} Tuner param: negative
     * resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelRequestthrottleModerateloadlagmsOverride(String v) { _formValues.put("i2pTunnelRequestthrottleModerateloadlagmsOverride", v); }
    /**
     * <p>Record the Step control for the
     * {@code i2p.tunnel.requestThrottle.moderateLoadLagMs} Tuner param: the largest
     * change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleModerateloadlagmsStep(String v) { _formValues.put("i2pTunnelRequestthrottleModerateloadlagmsStep", v); }
    /**
     * <p>Record the Default control for the
     * {@code i2p.tunnel.requestThrottle.percentLimit} Tuner param: the default the
     * auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottlePercentlimitDefault(String v) { _formValues.put("i2pTunnelRequestthrottlePercentlimitDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.tunnel.requestThrottle.percentLimit}
     * Tuner param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottlePercentlimitMax(String v) { _formValues.put("i2pTunnelRequestthrottlePercentlimitMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.tunnel.requestThrottle.percentLimit}
     * Tuner param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottlePercentlimitMin(String v) { _formValues.put("i2pTunnelRequestthrottlePercentlimitMin", v); }
    /**
     * <p>Record the Override control for the
     * {@code i2p.tunnel.requestThrottle.percentLimit} Tuner param: negative resumes
     * auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelRequestthrottlePercentlimitOverride(String v) { _formValues.put("i2pTunnelRequestthrottlePercentlimitOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.tunnel.requestThrottle.percentLimit}
     * Tuner param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottlePercentlimitStep(String v) { _formValues.put("i2pTunnelRequestthrottlePercentlimitStep", v); }
    /**
     * <p>Record the Default control for the
     * {@code i2p.tunnel.requestThrottle.rejectSteepness} Tuner param: the default the
     * auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleRejectsteepnessDefault(String v) { _formValues.put("i2pTunnelRequestthrottleRejectsteepnessDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.tunnel.requestThrottle.rejectSteepness}
     * Tuner param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleRejectsteepnessMax(String v) { _formValues.put("i2pTunnelRequestthrottleRejectsteepnessMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.tunnel.requestThrottle.rejectSteepness}
     * Tuner param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleRejectsteepnessMin(String v) { _formValues.put("i2pTunnelRequestthrottleRejectsteepnessMin", v); }
    /**
     * <p>Record the Override control for the
     * {@code i2p.tunnel.requestThrottle.rejectSteepness} Tuner param: negative resumes
     * auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelRequestthrottleRejectsteepnessOverride(String v) { _formValues.put("i2pTunnelRequestthrottleRejectsteepnessOverride", v); }
    /**
     * <p>Record the Step control for the
     * {@code i2p.tunnel.requestThrottle.rejectSteepness} Tuner param: the largest
     * change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleRejectsteepnessStep(String v) { _formValues.put("i2pTunnelRequestthrottleRejectsteepnessStep", v); }
    /**
     * <p>Record the Default control for the
     * {@code i2p.tunnel.requestThrottle.rejectThreshold} Tuner param: the default the
     * auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleRejectthresholdDefault(String v) { _formValues.put("i2pTunnelRequestthrottleRejectthresholdDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.tunnel.requestThrottle.rejectThreshold}
     * Tuner param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleRejectthresholdMax(String v) { _formValues.put("i2pTunnelRequestthrottleRejectthresholdMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.tunnel.requestThrottle.rejectThreshold}
     * Tuner param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleRejectthresholdMin(String v) { _formValues.put("i2pTunnelRequestthrottleRejectthresholdMin", v); }
    /**
     * <p>Record the Override control for the
     * {@code i2p.tunnel.requestThrottle.rejectThreshold} Tuner param: negative resumes
     * auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelRequestthrottleRejectthresholdOverride(String v) { _formValues.put("i2pTunnelRequestthrottleRejectthresholdOverride", v); }
    /**
     * <p>Record the Step control for the
     * {@code i2p.tunnel.requestThrottle.rejectThreshold} Tuner param: the largest
     * change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleRejectthresholdStep(String v) { _formValues.put("i2pTunnelRequestthrottleRejectthresholdStep", v); }
    /**
     * <p>Record the Default control submitted under the
     * i2pTunnelRequestthrottleSustainedhighloadms form prefix. No Tuner param
     * carries that prefix, so TUNED holds no entry for it and processForm()
     * never consumes the value.
     * @param v raw Default input text, never read
     */
    public void setI2pTunnelRequestthrottleSustainedhighloadmsDefault(String v) { _formValues.put("i2pTunnelRequestthrottleSustainedhighloadmsDefault", v); }
    /**
     * <p>Record the Max control submitted under the
     * i2pTunnelRequestthrottleSustainedhighloadms form prefix. No Tuner param
     * carries that prefix, so TUNED holds no entry for it and processForm()
     * never consumes the value.
     * @param v raw Max input text, never read
     */
    public void setI2pTunnelRequestthrottleSustainedhighloadmsMax(String v) { _formValues.put("i2pTunnelRequestthrottleSustainedhighloadmsMax", v); }
    /**
     * <p>Record the Min control submitted under the
     * i2pTunnelRequestthrottleSustainedhighloadms form prefix. No Tuner param
     * carries that prefix, so TUNED holds no entry for it and processForm()
     * never consumes the value.
     * @param v raw Min input text, never read
     */
    public void setI2pTunnelRequestthrottleSustainedhighloadmsMin(String v) { _formValues.put("i2pTunnelRequestthrottleSustainedhighloadmsMin", v); }
    /**
     * <p>Record the Override control submitted under the
     * i2pTunnelRequestthrottleSustainedhighloadms form prefix. No Tuner param
     * carries that prefix, so TUNED holds no entry for it and processForm()
     * never consumes the value.
     * @param v raw Override input text, never read
     */
    public void setI2pTunnelRequestthrottleSustainedhighloadmsOverride(String v) { _formValues.put("i2pTunnelRequestthrottleSustainedhighloadmsOverride", v); }
    /**
     * <p>Record the Step control submitted under the
     * i2pTunnelRequestthrottleSustainedhighloadms form prefix. No Tuner param
     * carries that prefix, so TUNED holds no entry for it and processForm()
     * never consumes the value.
     * @param v raw Step input text, never read
     */
    public void setI2pTunnelRequestthrottleSustainedhighloadmsStep(String v) { _formValues.put("i2pTunnelRequestthrottleSustainedhighloadmsStep", v); }
    /**
     * <p>Record the Default control for the
     * {@code i2p.tunnel.requestThrottle.sustainedModerateLoadMs} Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleSustainedmoderateloadmsDefault(String v) { _formValues.put("i2pTunnelRequestthrottleSustainedmoderateloadmsDefault", v); }
    /**
     * <p>Record the Max control for the
     * {@code i2p.tunnel.requestThrottle.sustainedModerateLoadMs} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleSustainedmoderateloadmsMax(String v) { _formValues.put("i2pTunnelRequestthrottleSustainedmoderateloadmsMax", v); }
    /**
     * <p>Record the Min control for the
     * {@code i2p.tunnel.requestThrottle.sustainedModerateLoadMs} Tuner param: the floor
     * the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleSustainedmoderateloadmsMin(String v) { _formValues.put("i2pTunnelRequestthrottleSustainedmoderateloadmsMin", v); }
    /**
     * <p>Record the Override control for the
     * {@code i2p.tunnel.requestThrottle.sustainedModerateLoadMs} Tuner param: negative
     * resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelRequestthrottleSustainedmoderateloadmsOverride(String v) { _formValues.put("i2pTunnelRequestthrottleSustainedmoderateloadmsOverride", v); }
    /**
     * <p>Record the Step control for the
     * {@code i2p.tunnel.requestThrottle.sustainedModerateLoadMs} Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelRequestthrottleSustainedmoderateloadmsStep(String v) { _formValues.put("i2pTunnelRequestthrottleSustainedmoderateloadmsStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.tunnel.socketConnectTimeout} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelSocketconnecttimeoutDefault(String v) { _formValues.put("i2pTunnelSocketconnecttimeoutDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.tunnel.socketConnectTimeout} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelSocketconnecttimeoutMax(String v) { _formValues.put("i2pTunnelSocketconnecttimeoutMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.tunnel.socketConnectTimeout} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelSocketconnecttimeoutMin(String v) { _formValues.put("i2pTunnelSocketconnecttimeoutMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.tunnel.socketConnectTimeout} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelSocketconnecttimeoutOverride(String v) { _formValues.put("i2pTunnelSocketconnecttimeoutOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.tunnel.socketConnectTimeout} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelSocketconnecttimeoutStep(String v) { _formValues.put("i2pTunnelSocketconnecttimeoutStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.tunnel.targetBuffer} Tuner param:
     * the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelTargetbufferDefault(String v) { _formValues.put("i2pTunnelTargetbufferDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.tunnel.targetBuffer} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelTargetbufferMax(String v) { _formValues.put("i2pTunnelTargetbufferMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.tunnel.targetBuffer} Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelTargetbufferMin(String v) { _formValues.put("i2pTunnelTargetbufferMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.tunnel.targetBuffer} Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelTargetbufferOverride(String v) { _formValues.put("i2pTunnelTargetbufferOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.tunnel.targetBuffer} Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelTargetbufferStep(String v) { _formValues.put("i2pTunnelTargetbufferStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.tunnel.untestedMultiplier} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2pTunnelUntestedmultiplierDefault(String v) { _formValues.put("i2pTunnelUntestedmultiplierDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.tunnel.untestedMultiplier} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2pTunnelUntestedmultiplierMax(String v) { _formValues.put("i2pTunnelUntestedmultiplierMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.tunnel.untestedMultiplier} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2pTunnelUntestedmultiplierMin(String v) { _formValues.put("i2pTunnelUntestedmultiplierMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.tunnel.untestedMultiplier} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2pTunnelUntestedmultiplierOverride(String v) { _formValues.put("i2pTunnelUntestedmultiplierOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.tunnel.untestedMultiplier} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2pTunnelUntestedmultiplierStep(String v) { _formValues.put("i2pTunnelUntestedmultiplierStep", v); }
    /**
     * <p>Record the Default control for the {@code i2ptunnel.clientRunner.max} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setI2ptunnelClientrunnerMaxDefault(String v) { _formValues.put("i2ptunnelClientrunnerMaxDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2ptunnel.clientRunner.max} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setI2ptunnelClientrunnerMaxMax(String v) { _formValues.put("i2ptunnelClientrunnerMaxMax", v); }
    /**
     * <p>Record the Min control for the {@code i2ptunnel.clientRunner.max} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setI2ptunnelClientrunnerMaxMin(String v) { _formValues.put("i2ptunnelClientrunnerMaxMin", v); }
    /**
     * <p>Record the Override control for the {@code i2ptunnel.clientRunner.max} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setI2ptunnelClientrunnerMaxOverride(String v) { _formValues.put("i2ptunnelClientrunnerMaxOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2ptunnel.clientRunner.max} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setI2ptunnelClientrunnerMaxStep(String v) { _formValues.put("i2ptunnelClientrunnerMaxStep", v); }
    /**
     * <p>Record the Default control for the MAX_LS_LOOKUP_TIME Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setMaxLsLookupTimeDefault(String v) { _formValues.put("maxLsLookupTimeDefault", v); }
    /**
     * <p>Record the Max control for the MAX_LS_LOOKUP_TIME Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setMaxLsLookupTimeMax(String v) { _formValues.put("maxLsLookupTimeMax", v); }
    /**
     * <p>Record the Min control for the MAX_LS_LOOKUP_TIME Tuner param: the floor
     * the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setMaxLsLookupTimeMin(String v) { _formValues.put("maxLsLookupTimeMin", v); }
    /**
     * <p>Record the Override control for the MAX_LS_LOOKUP_TIME Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setMaxLsLookupTimeOverride(String v) { _formValues.put("maxLsLookupTimeOverride", v); }
    /**
     * <p>Record the Step control for the MAX_LS_LOOKUP_TIME Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setMaxLsLookupTimeStep(String v) { _formValues.put("maxLsLookupTimeStep", v); }
    /**
     * <p>Record the Default control for the MAX_RI_LOOKUP_TIME Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setMaxRiLookupTimeDefault(String v) { _formValues.put("maxRiLookupTimeDefault", v); }
    /**
     * <p>Record the Max control for the MAX_RI_LOOKUP_TIME Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setMaxRiLookupTimeMax(String v) { _formValues.put("maxRiLookupTimeMax", v); }
    /**
     * <p>Record the Min control for the MAX_RI_LOOKUP_TIME Tuner param: the floor
     * the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setMaxRiLookupTimeMin(String v) { _formValues.put("maxRiLookupTimeMin", v); }
    /**
     * <p>Record the Override control for the MAX_RI_LOOKUP_TIME Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setMaxRiLookupTimeOverride(String v) { _formValues.put("maxRiLookupTimeOverride", v); }
    /**
     * <p>Record the Step control for the MAX_RI_LOOKUP_TIME Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setMaxRiLookupTimeStep(String v) { _formValues.put("maxRiLookupTimeStep", v); }
    /**
     * <p>Record the Default control for the NTCP_ESTABLISH_TIMEOUT Tuner param:
     * the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setNtcpEstablishTimeoutDefault(String v) { _formValues.put("ntcpEstablishTimeoutDefault", v); }
    /**
     * <p>Record the Max control for the NTCP_ESTABLISH_TIMEOUT Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setNtcpEstablishTimeoutMax(String v) { _formValues.put("ntcpEstablishTimeoutMax", v); }
    /**
     * <p>Record the Min control for the NTCP_ESTABLISH_TIMEOUT Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setNtcpEstablishTimeoutMin(String v) { _formValues.put("ntcpEstablishTimeoutMin", v); }
    /**
     * <p>Record the Override control for the NTCP_ESTABLISH_TIMEOUT Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setNtcpEstablishTimeoutOverride(String v) { _formValues.put("ntcpEstablishTimeoutOverride", v); }
    /**
     * <p>Record the Step control for the NTCP_ESTABLISH_TIMEOUT Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setNtcpEstablishTimeoutStep(String v) { _formValues.put("ntcpEstablishTimeoutStep", v); }
    /**
     * <p>Record the Default control for the {@code ntcp.failsafe.iterationFreq} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setNtcpFailsafeIterationfreqDefault(String v) { _formValues.put("ntcpFailsafeIterationfreqDefault", v); }
    /**
     * <p>Record the Max control for the {@code ntcp.failsafe.iterationFreq} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setNtcpFailsafeIterationfreqMax(String v) { _formValues.put("ntcpFailsafeIterationfreqMax", v); }
    /**
     * <p>Record the Min control for the {@code ntcp.failsafe.iterationFreq} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setNtcpFailsafeIterationfreqMin(String v) { _formValues.put("ntcpFailsafeIterationfreqMin", v); }
    /**
     * <p>Record the Override control for the {@code ntcp.failsafe.iterationFreq} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setNtcpFailsafeIterationfreqOverride(String v) { _formValues.put("ntcpFailsafeIterationfreqOverride", v); }
    /**
     * <p>Record the Step control for the {@code ntcp.failsafe.iterationFreq} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setNtcpFailsafeIterationfreqStep(String v) { _formValues.put("ntcpFailsafeIterationfreqStep", v); }
    /**
     * <p>Record the Default control for the {@code ntcp.maxWriteBufs} Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setNtcpMaxwritebufsDefault(String v) { _formValues.put("ntcpMaxwritebufsDefault", v); }
    /**
     * <p>Record the Max control for the {@code ntcp.maxWriteBufs} Tuner param: the ceiling
     * the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setNtcpMaxwritebufsMax(String v) { _formValues.put("ntcpMaxwritebufsMax", v); }
    /**
     * <p>Record the Min control for the {@code ntcp.maxWriteBufs} Tuner param: the floor
     * the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setNtcpMaxwritebufsMin(String v) { _formValues.put("ntcpMaxwritebufsMin", v); }
    /**
     * <p>Record the Override control for the {@code ntcp.maxWriteBufs} Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setNtcpMaxwritebufsOverride(String v) { _formValues.put("ntcpMaxwritebufsOverride", v); }
    /**
     * <p>Record the Step control for the {@code ntcp.maxWriteBufs} Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setNtcpMaxwritebufsStep(String v) { _formValues.put("ntcpMaxwritebufsStep", v); }
    /**
     * <p>Record the Default control for the {@code ntcp.reader.threads} Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setNtcpReaderThreadsDefault(String v) { _formValues.put("ntcpReaderThreadsDefault", v); }
    /**
     * <p>Record the Max control for the {@code ntcp.reader.threads} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setNtcpReaderThreadsMax(String v) { _formValues.put("ntcpReaderThreadsMax", v); }
    /**
     * <p>Record the Min control for the {@code ntcp.reader.threads} Tuner param: the floor
     * the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setNtcpReaderThreadsMin(String v) { _formValues.put("ntcpReaderThreadsMin", v); }
    /**
     * <p>Record the Override control for the {@code ntcp.reader.threads} Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setNtcpReaderThreadsOverride(String v) { _formValues.put("ntcpReaderThreadsOverride", v); }
    /**
     * <p>Record the Step control for the {@code ntcp.reader.threads} Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setNtcpReaderThreadsStep(String v) { _formValues.put("ntcpReaderThreadsStep", v); }
    /**
     * <p>Record the Default control for the {@code ntcp.sendPool.capacity} Tuner param:
     * the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setNtcpSendpoolCapacityDefault(String v) { _formValues.put("ntcpSendpoolCapacityDefault", v); }
    /**
     * <p>Record the Max control for the {@code ntcp.sendPool.capacity} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setNtcpSendpoolCapacityMax(String v) { _formValues.put("ntcpSendpoolCapacityMax", v); }
    /**
     * <p>Record the Min control for the {@code ntcp.sendPool.capacity} Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setNtcpSendpoolCapacityMin(String v) { _formValues.put("ntcpSendpoolCapacityMin", v); }
    /**
     * <p>Record the Override control for the {@code ntcp.sendPool.capacity} Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setNtcpSendpoolCapacityOverride(String v) { _formValues.put("ntcpSendpoolCapacityOverride", v); }
    /**
     * <p>Record the Step control for the {@code ntcp.sendPool.capacity} Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setNtcpSendpoolCapacityStep(String v) { _formValues.put("ntcpSendpoolCapacityStep", v); }
    /**
     * <p>Record the Default control for the {@code ntcp.writer.threads} Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setNtcpWriterThreadsDefault(String v) { _formValues.put("ntcpWriterThreadsDefault", v); }
    /**
     * <p>Record the Max control for the {@code ntcp.writer.threads} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setNtcpWriterThreadsMax(String v) { _formValues.put("ntcpWriterThreadsMax", v); }
    /**
     * <p>Record the Min control for the {@code ntcp.writer.threads} Tuner param: the floor
     * the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setNtcpWriterThreadsMin(String v) { _formValues.put("ntcpWriterThreadsMin", v); }
    /**
     * <p>Record the Override control for the {@code ntcp.writer.threads} Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setNtcpWriterThreadsOverride(String v) { _formValues.put("ntcpWriterThreadsOverride", v); }
    /**
     * <p>Record the Step control for the {@code ntcp.writer.threads} Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setNtcpWriterThreadsStep(String v) { _formValues.put("ntcpWriterThreadsStep", v); }
    /**
     * <p>Record the Default control for the rdns.corePoolSize Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setRdnsCorepoolsizeDefault(String v) { _formValues.put("rdnsCorepoolsizeDefault", v); }
    /**
     * <p>Record the Max control for the rdns.corePoolSize Tuner param: the ceiling
     * the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setRdnsCorepoolsizeMax(String v) { _formValues.put("rdnsCorepoolsizeMax", v); }
    /**
     * <p>Record the Min control for the rdns.corePoolSize Tuner param: the floor
     * the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setRdnsCorepoolsizeMin(String v) { _formValues.put("rdnsCorepoolsizeMin", v); }
    /**
     * <p>Record the Override control for the rdns.corePoolSize Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setRdnsCorepoolsizeOverride(String v) { _formValues.put("rdnsCorepoolsizeOverride", v); }
    /**
     * <p>Record the Step control for the rdns.corePoolSize Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setRdnsCorepoolsizeStep(String v) { _formValues.put("rdnsCorepoolsizeStep", v); }
    /**
     * <p>Record the Default control for the RED_MAX_DROP_PROB Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setRedMaxDropProbDefault(String v) { _formValues.put("redMaxDropProbDefault", v); }
    /**
     * <p>Record the Max control for the RED_MAX_DROP_PROB Tuner param: the ceiling
     * the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setRedMaxDropProbMax(String v) { _formValues.put("redMaxDropProbMax", v); }
    /**
     * <p>Record the Min control for the RED_MAX_DROP_PROB Tuner param: the floor
     * the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setRedMaxDropProbMin(String v) { _formValues.put("redMaxDropProbMin", v); }
    /**
     * <p>Record the Override control for the RED_MAX_DROP_PROB Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setRedMaxDropProbOverride(String v) { _formValues.put("redMaxDropProbOverride", v); }
    /**
     * <p>Record the Step control for the RED_MAX_DROP_PROB Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setRedMaxDropProbStep(String v) { _formValues.put("redMaxDropProbStep", v); }
    /**
     * <p>Record the Default control for the RED_MAX_THRESHOLD Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setRedMaxThresholdDefault(String v) { _formValues.put("redMaxThresholdDefault", v); }
    /**
     * <p>Record the Max control for the RED_MAX_THRESHOLD Tuner param: the ceiling
     * the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setRedMaxThresholdMax(String v) { _formValues.put("redMaxThresholdMax", v); }
    /**
     * <p>Record the Min control for the RED_MAX_THRESHOLD Tuner param: the floor
     * the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setRedMaxThresholdMin(String v) { _formValues.put("redMaxThresholdMin", v); }
    /**
     * <p>Record the Override control for the RED_MAX_THRESHOLD Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setRedMaxThresholdOverride(String v) { _formValues.put("redMaxThresholdOverride", v); }
    /**
     * <p>Record the Step control for the RED_MAX_THRESHOLD Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setRedMaxThresholdStep(String v) { _formValues.put("redMaxThresholdStep", v); }
    /**
     * <p>Record the Default control for the RED_MIN_THRESHOLD Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setRedMinThresholdDefault(String v) { _formValues.put("redMinThresholdDefault", v); }
    /**
     * <p>Record the Max control for the RED_MIN_THRESHOLD Tuner param: the ceiling
     * the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setRedMinThresholdMax(String v) { _formValues.put("redMinThresholdMax", v); }
    /**
     * <p>Record the Min control for the RED_MIN_THRESHOLD Tuner param: the floor
     * the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setRedMinThresholdMin(String v) { _formValues.put("redMinThresholdMin", v); }
    /**
     * <p>Record the Override control for the RED_MIN_THRESHOLD Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setRedMinThresholdOverride(String v) { _formValues.put("redMinThresholdOverride", v); }
    /**
     * <p>Record the Step control for the RED_MIN_THRESHOLD Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setRedMinThresholdStep(String v) { _formValues.put("redMinThresholdStep", v); }
    /**
     * <p>Record the Default control for the {@code router.buildHandlerThreads} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setRouterBuildhandlerthreadsDefault(String v) { _formValues.put("routerBuildhandlerthreadsDefault", v); }
    /**
     * <p>Record the Max control for the {@code router.buildHandlerThreads} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setRouterBuildhandlerthreadsMax(String v) { _formValues.put("routerBuildhandlerthreadsMax", v); }
    /**
     * <p>Record the Min control for the {@code router.buildHandlerThreads} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setRouterBuildhandlerthreadsMin(String v) { _formValues.put("routerBuildhandlerthreadsMin", v); }
    /**
     * <p>Record the Override control for the {@code router.buildHandlerThreads} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setRouterBuildhandlerthreadsOverride(String v) { _formValues.put("routerBuildhandlerthreadsOverride", v); }
    /**
     * <p>Record the Step control for the {@code router.buildHandlerThreads} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setRouterBuildhandlerthreadsStep(String v) { _formValues.put("routerBuildhandlerthreadsStep", v); }
    /**
     * <p>Record the Default control for the {@code router.defaultProcessingTimeThrottle}
     * Tuner param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setRouterDefaultprocessingtimethrottleDefault(String v) { _formValues.put("routerDefaultprocessingtimethrottleDefault", v); }
    /**
     * <p>Record the Max control for the {@code router.defaultProcessingTimeThrottle} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setRouterDefaultprocessingtimethrottleMax(String v) { _formValues.put("routerDefaultprocessingtimethrottleMax", v); }
    /**
     * <p>Record the Min control for the {@code router.defaultProcessingTimeThrottle} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setRouterDefaultprocessingtimethrottleMin(String v) { _formValues.put("routerDefaultprocessingtimethrottleMin", v); }
    /**
     * <p>Record the Override control for the {@code router.defaultProcessingTimeThrottle}
     * Tuner param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setRouterDefaultprocessingtimethrottleOverride(String v) { _formValues.put("routerDefaultprocessingtimethrottleOverride", v); }
    /**
     * <p>Record the Step control for the {@code router.defaultProcessingTimeThrottle}
     * Tuner param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setRouterDefaultprocessingtimethrottleStep(String v) { _formValues.put("routerDefaultprocessingtimethrottleStep", v); }
    /**
     * <p>Record the Default control for the {@code tunnel.build.maxConcurrent} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setTunnelBuildMaxconcurrentDefault(String v) { _formValues.put("tunnelBuildMaxconcurrentDefault", v); }
    /**
     * <p>Record the Max control for the {@code tunnel.build.maxConcurrent} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setTunnelBuildMaxconcurrentMax(String v) { _formValues.put("tunnelBuildMaxconcurrentMax", v); }
    /**
     * <p>Record the Min control for the {@code tunnel.build.maxConcurrent} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setTunnelBuildMaxconcurrentMin(String v) { _formValues.put("tunnelBuildMaxconcurrentMin", v); }
    /**
     * <p>Record the Override control for the {@code tunnel.build.maxConcurrent} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setTunnelBuildMaxconcurrentOverride(String v) { _formValues.put("tunnelBuildMaxconcurrentOverride", v); }
    /**
     * <p>Record the Step control for the {@code tunnel.build.maxConcurrent} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setTunnelBuildMaxconcurrentStep(String v) { _formValues.put("tunnelBuildMaxconcurrentStep", v); }
    /**
     * <p>Record the Default control for the
     * {@code tunnel.peerSelection.activityWindowMultiplier} Tuner param: the default
     * the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setTunnelPeerselectionActivitywindowmultiplierDefault(String v) { _formValues.put("tunnelPeerselectionActivitywindowmultiplierDefault", v); }
    /**
     * <p>Record the Max control for the
     * {@code tunnel.peerSelection.activityWindowMultiplier} Tuner param: the ceiling
     * the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setTunnelPeerselectionActivitywindowmultiplierMax(String v) { _formValues.put("tunnelPeerselectionActivitywindowmultiplierMax", v); }
    /**
     * <p>Record the Min control for the
     * {@code tunnel.peerSelection.activityWindowMultiplier} Tuner param: the floor the
     * auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setTunnelPeerselectionActivitywindowmultiplierMin(String v) { _formValues.put("tunnelPeerselectionActivitywindowmultiplierMin", v); }
    /**
     * <p>Record the Override control for the
     * {@code tunnel.peerSelection.activityWindowMultiplier} Tuner param: negative
     * resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setTunnelPeerselectionActivitywindowmultiplierOverride(String v) { _formValues.put("tunnelPeerselectionActivitywindowmultiplierOverride", v); }
    /**
     * <p>Record the Step control for the
     * {@code tunnel.peerSelection.activityWindowMultiplier} Tuner param: the largest
     * change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setTunnelPeerselectionActivitywindowmultiplierStep(String v) { _formValues.put("tunnelPeerselectionActivitywindowmultiplierStep", v); }
    /**
     * <p>Record the Default control for the {@code tunnel.pool.backoffMs} Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setTunnelPoolBackoffmsDefault(String v) { _formValues.put("tunnelPoolBackoffmsDefault", v); }
    /**
     * <p>Record the Max control for the {@code tunnel.pool.backoffMs} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setTunnelPoolBackoffmsMax(String v) { _formValues.put("tunnelPoolBackoffmsMax", v); }
    /**
     * <p>Record the Min control for the {@code tunnel.pool.backoffMs} Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setTunnelPoolBackoffmsMin(String v) { _formValues.put("tunnelPoolBackoffmsMin", v); }
    /**
     * <p>Record the Override control for the {@code tunnel.pool.backoffMs} Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setTunnelPoolBackoffmsOverride(String v) { _formValues.put("tunnelPoolBackoffmsOverride", v); }
    /**
     * <p>Record the Step control for the {@code tunnel.pool.backoffMs} Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setTunnelPoolBackoffmsStep(String v) { _formValues.put("tunnelPoolBackoffmsStep", v); }
    /**
     * <p>Record the Default control for the {@code tunnel.pool.failureThreshold} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setTunnelPoolFailurethresholdDefault(String v) { _formValues.put("tunnelPoolFailurethresholdDefault", v); }
    /**
     * <p>Record the Max control for the {@code tunnel.pool.failureThreshold} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setTunnelPoolFailurethresholdMax(String v) { _formValues.put("tunnelPoolFailurethresholdMax", v); }
    /**
     * <p>Record the Min control for the {@code tunnel.pool.failureThreshold} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setTunnelPoolFailurethresholdMin(String v) { _formValues.put("tunnelPoolFailurethresholdMin", v); }
    /**
     * <p>Record the Override control for the {@code tunnel.pool.failureThreshold} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setTunnelPoolFailurethresholdOverride(String v) { _formValues.put("tunnelPoolFailurethresholdOverride", v); }
    /**
     * <p>Record the Step control for the {@code tunnel.pool.failureThreshold} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setTunnelPoolFailurethresholdStep(String v) { _formValues.put("tunnelPoolFailurethresholdStep", v); }
    /**
     * <p>Record the Default control for the {@code tunnel.pool.rotationReserve} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setTunnelPoolRotationreserveDefault(String v) { _formValues.put("tunnelPoolRotationreserveDefault", v); }
    /**
     * <p>Record the Max control for the {@code tunnel.pool.rotationReserve} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setTunnelPoolRotationreserveMax(String v) { _formValues.put("tunnelPoolRotationreserveMax", v); }
    /**
     * <p>Record the Min control for the {@code tunnel.pool.rotationReserve} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setTunnelPoolRotationreserveMin(String v) { _formValues.put("tunnelPoolRotationreserveMin", v); }
    /**
     * <p>Record the Override control for the {@code tunnel.pool.rotationReserve} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setTunnelPoolRotationreserveOverride(String v) { _formValues.put("tunnelPoolRotationreserveOverride", v); }
    /**
     * <p>Record the Step control for the {@code tunnel.pool.rotationReserve} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setTunnelPoolRotationreserveStep(String v) { _formValues.put("tunnelPoolRotationreserveStep", v); }
    /**
     * <p>Record the Default control for the {@code tunnel.pumper.queueCapacity} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setTunnelPumperQueuecapacityDefault(String v) { _formValues.put("tunnelPumperQueuecapacityDefault", v); }
    /**
     * <p>Record the Max control for the {@code tunnel.pumper.queueCapacity} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setTunnelPumperQueuecapacityMax(String v) { _formValues.put("tunnelPumperQueuecapacityMax", v); }
    /**
     * <p>Record the Min control for the {@code tunnel.pumper.queueCapacity} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setTunnelPumperQueuecapacityMin(String v) { _formValues.put("tunnelPumperQueuecapacityMin", v); }
    /**
     * <p>Record the Override control for the {@code tunnel.pumper.queueCapacity} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setTunnelPumperQueuecapacityOverride(String v) { _formValues.put("tunnelPumperQueuecapacityOverride", v); }
    /**
     * <p>Record the Step control for the {@code tunnel.pumper.queueCapacity} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setTunnelPumperQueuecapacityStep(String v) { _formValues.put("tunnelPumperQueuecapacityStep", v); }
    /**
     * <p>Record the Default control for the {@code tunnel.pumper.threads} Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setTunnelPumperThreadsDefault(String v) { _formValues.put("tunnelPumperThreadsDefault", v); }
    /**
     * <p>Record the Max control for the {@code tunnel.pumper.threads} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setTunnelPumperThreadsMax(String v) { _formValues.put("tunnelPumperThreadsMax", v); }
    /**
     * <p>Record the Min control for the {@code tunnel.pumper.threads} Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setTunnelPumperThreadsMin(String v) { _formValues.put("tunnelPumperThreadsMin", v); }
    /**
     * <p>Record the Override control for the {@code tunnel.pumper.threads} Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setTunnelPumperThreadsOverride(String v) { _formValues.put("tunnelPumperThreadsOverride", v); }
    /**
     * <p>Record the Step control for the {@code tunnel.pumper.threads} Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setTunnelPumperThreadsStep(String v) { _formValues.put("tunnelPumperThreadsStep", v); }
    /**
     * <p>Record the Default control for the {@code tunnel.testJob.maxQueued} Tuner param:
     * the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setTunnelTestjobMaxqueuedDefault(String v) { _formValues.put("tunnelTestjobMaxqueuedDefault", v); }
    /**
     * <p>Record the Max control for the {@code tunnel.testJob.maxQueued} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setTunnelTestjobMaxqueuedMax(String v) { _formValues.put("tunnelTestjobMaxqueuedMax", v); }
    /**
     * <p>Record the Min control for the {@code tunnel.testJob.maxQueued} Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setTunnelTestjobMaxqueuedMin(String v) { _formValues.put("tunnelTestjobMaxqueuedMin", v); }
    /**
     * <p>Record the Override control for the {@code tunnel.testJob.maxQueued} Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setTunnelTestjobMaxqueuedOverride(String v) { _formValues.put("tunnelTestjobMaxqueuedOverride", v); }
    /**
     * <p>Record the Step control for the {@code tunnel.testJob.maxQueued} Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setTunnelTestjobMaxqueuedStep(String v) { _formValues.put("tunnelTestjobMaxqueuedStep", v); }
    /**
     * <p>Record the Default control for the {@code tunnel.testJob.maxTestDelay} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setTunnelTestjobMaxtestdelayDefault(String v) { _formValues.put("tunnelTestjobMaxtestdelayDefault", v); }
    /**
     * <p>Record the Max control for the {@code tunnel.testJob.maxTestDelay} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setTunnelTestjobMaxtestdelayMax(String v) { _formValues.put("tunnelTestjobMaxtestdelayMax", v); }
    /**
     * <p>Record the Min control for the {@code tunnel.testJob.maxTestDelay} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setTunnelTestjobMaxtestdelayMin(String v) { _formValues.put("tunnelTestjobMaxtestdelayMin", v); }
    /**
     * <p>Record the Override control for the {@code tunnel.testJob.maxTestDelay} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setTunnelTestjobMaxtestdelayOverride(String v) { _formValues.put("tunnelTestjobMaxtestdelayOverride", v); }
    /**
     * <p>Record the Step control for the {@code tunnel.testJob.maxTestDelay} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setTunnelTestjobMaxtestdelayStep(String v) { _formValues.put("tunnelTestjobMaxtestdelayStep", v); }
    /**
     * <p>Record the Default control for the {@code tunnel.testJob.minTestDelay} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setTunnelTestjobMintestdelayDefault(String v) { _formValues.put("tunnelTestjobMintestdelayDefault", v); }
    /**
     * <p>Record the Max control for the {@code tunnel.testJob.minTestDelay} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setTunnelTestjobMintestdelayMax(String v) { _formValues.put("tunnelTestjobMintestdelayMax", v); }
    /**
     * <p>Record the Min control for the {@code tunnel.testJob.minTestDelay} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setTunnelTestjobMintestdelayMin(String v) { _formValues.put("tunnelTestjobMintestdelayMin", v); }
    /**
     * <p>Record the Override control for the {@code tunnel.testJob.minTestDelay} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setTunnelTestjobMintestdelayOverride(String v) { _formValues.put("tunnelTestjobMintestdelayOverride", v); }
    /**
     * <p>Record the Step control for the {@code tunnel.testJob.minTestDelay} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setTunnelTestjobMintestdelayStep(String v) { _formValues.put("tunnelTestjobMintestdelayStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.tunnel.testJob.maxTestPeriod} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setTunnelTestjobMaxtestperiodDefault(String v) { _formValues.put("tunnelTestjobMaxtestperiodDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.tunnel.testJob.maxTestPeriod} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setTunnelTestjobMaxtestperiodMax(String v) { _formValues.put("tunnelTestjobMaxtestperiodMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.tunnel.testJob.maxTestPeriod} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setTunnelTestjobMaxtestperiodMin(String v) { _formValues.put("tunnelTestjobMaxtestperiodMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.tunnel.testJob.maxTestPeriod}
     * Tuner param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setTunnelTestjobMaxtestperiodOverride(String v) { _formValues.put("tunnelTestjobMaxtestperiodOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.tunnel.testJob.maxTestPeriod} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setTunnelTestjobMaxtestperiodStep(String v) { _formValues.put("tunnelTestjobMaxtestperiodStep", v); }
    /**
     * <p>Record the Default control for the {@code i2p.tunnel.testJob.minTestPeriod} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setTunnelTestjobMintestperiodDefault(String v) { _formValues.put("tunnelTestjobMintestperiodDefault", v); }
    /**
     * <p>Record the Max control for the {@code i2p.tunnel.testJob.minTestPeriod} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setTunnelTestjobMintestperiodMax(String v) { _formValues.put("tunnelTestjobMintestperiodMax", v); }
    /**
     * <p>Record the Min control for the {@code i2p.tunnel.testJob.minTestPeriod} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setTunnelTestjobMintestperiodMin(String v) { _formValues.put("tunnelTestjobMintestperiodMin", v); }
    /**
     * <p>Record the Override control for the {@code i2p.tunnel.testJob.minTestPeriod}
     * Tuner param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setTunnelTestjobMintestperiodOverride(String v) { _formValues.put("tunnelTestjobMintestperiodOverride", v); }
    /**
     * <p>Record the Step control for the {@code i2p.tunnel.testJob.minTestPeriod} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setTunnelTestjobMintestperiodStep(String v) { _formValues.put("tunnelTestjobMintestperiodStep", v); }
    /**
     * <p>Record the Default control for the {@code udp.establish.maxQueuedOutbound} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setUdpEstablishMaxqueuedoutboundDefault(String v) { _formValues.put("udpEstablishMaxqueuedoutboundDefault", v); }
    /**
     * <p>Record the Max control for the {@code udp.establish.maxQueuedOutbound} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setUdpEstablishMaxqueuedoutboundMax(String v) { _formValues.put("udpEstablishMaxqueuedoutboundMax", v); }
    /**
     * <p>Record the Min control for the {@code udp.establish.maxQueuedOutbound} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setUdpEstablishMaxqueuedoutboundMin(String v) { _formValues.put("udpEstablishMaxqueuedoutboundMin", v); }
    /**
     * <p>Record the Override control for the {@code udp.establish.maxQueuedOutbound} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setUdpEstablishMaxqueuedoutboundOverride(String v) { _formValues.put("udpEstablishMaxqueuedoutboundOverride", v); }
    /**
     * <p>Record the Step control for the {@code udp.establish.maxQueuedOutbound} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setUdpEstablishMaxqueuedoutboundStep(String v) { _formValues.put("udpEstablishMaxqueuedoutboundStep", v); }
    /**
     * <p>Record the Default control for the {@code udp.peer.concurrentMaxMessages} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setUdpPeerConcurrentmaxmessagesDefault(String v) { _formValues.put("udpPeerConcurrentmaxmessagesDefault", v); }
    /**
     * <p>Record the Max control for the {@code udp.peer.concurrentMaxMessages} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setUdpPeerConcurrentmaxmessagesMax(String v) { _formValues.put("udpPeerConcurrentmaxmessagesMax", v); }
    /**
     * <p>Record the Min control for the {@code udp.peer.concurrentMaxMessages} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setUdpPeerConcurrentmaxmessagesMin(String v) { _formValues.put("udpPeerConcurrentmaxmessagesMin", v); }
    /**
     * <p>Record the Override control for the {@code udp.peer.concurrentMaxMessages} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setUdpPeerConcurrentmaxmessagesOverride(String v) { _formValues.put("udpPeerConcurrentmaxmessagesOverride", v); }
    /**
     * <p>Record the Step control for the {@code udp.peer.concurrentMaxMessages} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setUdpPeerConcurrentmaxmessagesStep(String v) { _formValues.put("udpPeerConcurrentmaxmessagesStep", v); }
    /**
     * <p>Record the Default control for the {@code udp.peer.initConcurrentMsgs} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setUdpPeerInitconcurrentmsgsDefault(String v) { _formValues.put("udpPeerInitconcurrentmsgsDefault", v); }
    /**
     * <p>Record the Max control for the {@code udp.peer.initConcurrentMsgs} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setUdpPeerInitconcurrentmsgsMax(String v) { _formValues.put("udpPeerInitconcurrentmsgsMax", v); }
    /**
     * <p>Record the Min control for the {@code udp.peer.initConcurrentMsgs} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setUdpPeerInitconcurrentmsgsMin(String v) { _formValues.put("udpPeerInitconcurrentmsgsMin", v); }
    /**
     * <p>Record the Override control for the {@code udp.peer.initConcurrentMsgs} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setUdpPeerInitconcurrentmsgsOverride(String v) { _formValues.put("udpPeerInitconcurrentmsgsOverride", v); }
    /**
     * <p>Record the Step control for the {@code udp.peer.initConcurrentMsgs} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setUdpPeerInitconcurrentmsgsStep(String v) { _formValues.put("udpPeerInitconcurrentmsgsStep", v); }
    /**
     * <p>Record the Default control for the {@code udp.peer.initRTO} Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setUdpPeerInitrtoDefault(String v) { _formValues.put("udpPeerInitrtoDefault", v); }
    /**
     * <p>Record the Max control for the {@code udp.peer.initRTO} Tuner param: the ceiling
     * the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setUdpPeerInitrtoMax(String v) { _formValues.put("udpPeerInitrtoMax", v); }
    /**
     * <p>Record the Min control for the {@code udp.peer.initRTO} Tuner param: the floor
     * the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setUdpPeerInitrtoMin(String v) { _formValues.put("udpPeerInitrtoMin", v); }
    /**
     * <p>Record the Override control for the {@code udp.peer.initRTO} Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setUdpPeerInitrtoOverride(String v) { _formValues.put("udpPeerInitrtoOverride", v); }
    /**
     * <p>Record the Step control for the {@code udp.peer.initRTO} Tuner param: the largest
     * change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setUdpPeerInitrtoStep(String v) { _formValues.put("udpPeerInitrtoStep", v); }
    /**
     * <p>Record the Default control for the {@code udp.peer.maxRTO} Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setUdpPeerMaxrtoDefault(String v) { _formValues.put("udpPeerMaxrtoDefault", v); }
    /**
     * <p>Record the Max control for the {@code udp.peer.maxRTO} Tuner param: the ceiling
     * the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setUdpPeerMaxrtoMax(String v) { _formValues.put("udpPeerMaxrtoMax", v); }
    /**
     * <p>Record the Min control for the {@code udp.peer.maxRTO} Tuner param: the floor the
     * auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setUdpPeerMaxrtoMin(String v) { _formValues.put("udpPeerMaxrtoMin", v); }
    /**
     * <p>Record the Override control for the {@code udp.peer.maxRTO} Tuner param: negative
     * resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setUdpPeerMaxrtoOverride(String v) { _formValues.put("udpPeerMaxrtoOverride", v); }
    /**
     * <p>Record the Step control for the {@code udp.peer.maxRTO} Tuner param: the largest
     * change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setUdpPeerMaxrtoStep(String v) { _formValues.put("udpPeerMaxrtoStep", v); }
    /**
     * <p>Record the Default control for the {@code udp.peer.maxSendWindow} Tuner param:
     * the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setUdpPeerMaxsendwindowDefault(String v) { _formValues.put("udpPeerMaxsendwindowDefault", v); }
    /**
     * <p>Record the Max control for the {@code udp.peer.maxSendWindow} Tuner param: the
     * ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setUdpPeerMaxsendwindowMax(String v) { _formValues.put("udpPeerMaxsendwindowMax", v); }
    /**
     * <p>Record the Min control for the {@code udp.peer.maxSendWindow} Tuner param: the
     * floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setUdpPeerMaxsendwindowMin(String v) { _formValues.put("udpPeerMaxsendwindowMin", v); }
    /**
     * <p>Record the Override control for the {@code udp.peer.maxSendWindow} Tuner param:
     * negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setUdpPeerMaxsendwindowOverride(String v) { _formValues.put("udpPeerMaxsendwindowOverride", v); }
    /**
     * <p>Record the Step control for the {@code udp.peer.maxSendWindow} Tuner param: the
     * largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setUdpPeerMaxsendwindowStep(String v) { _formValues.put("udpPeerMaxsendwindowStep", v); }
    /**
     * <p>Record the Default control for the {@code udp.peer.minConcurrentMsgs} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setUdpPeerMinconcurrentmsgsDefault(String v) { _formValues.put("udpPeerMinconcurrentmsgsDefault", v); }
    /**
     * <p>Record the Max control for the {@code udp.peer.minConcurrentMsgs} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setUdpPeerMinconcurrentmsgsMax(String v) { _formValues.put("udpPeerMinconcurrentmsgsMax", v); }
    /**
     * <p>Record the Min control for the {@code udp.peer.minConcurrentMsgs} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setUdpPeerMinconcurrentmsgsMin(String v) { _formValues.put("udpPeerMinconcurrentmsgsMin", v); }
    /**
     * <p>Record the Override control for the {@code udp.peer.minConcurrentMsgs} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setUdpPeerMinconcurrentmsgsOverride(String v) { _formValues.put("udpPeerMinconcurrentmsgsOverride", v); }
    /**
     * <p>Record the Step control for the {@code udp.peer.minConcurrentMsgs} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setUdpPeerMinconcurrentmsgsStep(String v) { _formValues.put("udpPeerMinconcurrentmsgsStep", v); }
    /**
     * <p>Record the Default control for the {@code udp.peer.minRTO} Tuner param: the
     * default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setUdpPeerMinrtoDefault(String v) { _formValues.put("udpPeerMinrtoDefault", v); }
    /**
     * <p>Record the Max control for the {@code udp.peer.minRTO} Tuner param: the ceiling
     * the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setUdpPeerMinrtoMax(String v) { _formValues.put("udpPeerMinrtoMax", v); }
    /**
     * <p>Record the Min control for the {@code udp.peer.minRTO} Tuner param: the floor the
     * auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setUdpPeerMinrtoMin(String v) { _formValues.put("udpPeerMinrtoMin", v); }
    /**
     * <p>Record the Override control for the {@code udp.peer.minRTO} Tuner param: negative
     * resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setUdpPeerMinrtoOverride(String v) { _formValues.put("udpPeerMinrtoOverride", v); }
    /**
     * <p>Record the Step control for the {@code udp.peer.minRTO} Tuner param: the largest
     * change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setUdpPeerMinrtoStep(String v) { _formValues.put("udpPeerMinrtoStep", v); }
    /**
     * <p>Record the Default control for the {@code udp.peer.outboundMsgExpiration} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setUdpPeerOutboundmsgexpirationDefault(String v) { _formValues.put("udpPeerOutboundmsgexpirationDefault", v); }
    /**
     * <p>Record the Max control for the {@code udp.peer.outboundMsgExpiration} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setUdpPeerOutboundmsgexpirationMax(String v) { _formValues.put("udpPeerOutboundmsgexpirationMax", v); }
    /**
     * <p>Record the Min control for the {@code udp.peer.outboundMsgExpiration} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setUdpPeerOutboundmsgexpirationMin(String v) { _formValues.put("udpPeerOutboundmsgexpirationMin", v); }
    /**
     * <p>Record the Override control for the {@code udp.peer.outboundMsgExpiration} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setUdpPeerOutboundmsgexpirationOverride(String v) { _formValues.put("udpPeerOutboundmsgexpirationOverride", v); }
    /**
     * <p>Record the Step control for the {@code udp.peer.outboundMsgExpiration} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setUdpPeerOutboundmsgexpirationStep(String v) { _formValues.put("udpPeerOutboundmsgexpirationStep", v); }
    /**
     * <p>Record the Default control for the {@code udp.peer.postRTOWindowMTUs} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setUdpPeerPostrtowindowmtusDefault(String v) { _formValues.put("udpPeerPostrtowindowmtusDefault", v); }
    /**
     * <p>Record the Max control for the {@code udp.peer.postRTOWindowMTUs} Tuner param:
     * the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setUdpPeerPostrtowindowmtusMax(String v) { _formValues.put("udpPeerPostrtowindowmtusMax", v); }
    /**
     * <p>Record the Min control for the {@code udp.peer.postRTOWindowMTUs} Tuner param:
     * the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setUdpPeerPostrtowindowmtusMin(String v) { _formValues.put("udpPeerPostrtowindowmtusMin", v); }
    /**
     * <p>Record the Override control for the {@code udp.peer.postRTOWindowMTUs} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setUdpPeerPostrtowindowmtusOverride(String v) { _formValues.put("udpPeerPostrtowindowmtusOverride", v); }
    /**
     * <p>Record the Step control for the {@code udp.peer.postRTOWindowMTUs} Tuner param:
     * the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setUdpPeerPostrtowindowmtusStep(String v) { _formValues.put("udpPeerPostrtowindowmtusStep", v); }
    /**
     * <p>Record the Default control for the {@code udp.peer.sentMessagesCleanTime} Tuner
     * param: the default the auto-tuner starts from and reverts toward.
     * @param v raw text from the Default input, parsed by saveField()
     */
    public void setUdpPeerSentmessagescleantimeDefault(String v) { _formValues.put("udpPeerSentmessagescleantimeDefault", v); }
    /**
     * <p>Record the Max control for the {@code udp.peer.sentMessagesCleanTime} Tuner
     * param: the ceiling the auto-tuner will not go above.
     * @param v raw text from the Max input, parsed by saveField()
     */
    public void setUdpPeerSentmessagescleantimeMax(String v) { _formValues.put("udpPeerSentmessagescleantimeMax", v); }
    /**
     * <p>Record the Min control for the {@code udp.peer.sentMessagesCleanTime} Tuner
     * param: the floor the auto-tuner will not go below.
     * @param v raw text from the Min input, parsed by saveField()
     */
    public void setUdpPeerSentmessagescleantimeMin(String v) { _formValues.put("udpPeerSentmessagescleantimeMin", v); }
    /**
     * <p>Record the Override control for the {@code udp.peer.sentMessagesCleanTime} Tuner
     * param: negative resumes auto-tuning, non-negative locks a value.
     * @param v form value: "-1" = auto, otherwise a manual lock
     */
    public void setUdpPeerSentmessagescleantimeOverride(String v) { _formValues.put("udpPeerSentmessagescleantimeOverride", v); }
    /**
     * <p>Record the Step control for the {@code udp.peer.sentMessagesCleanTime} Tuner
     * param: the largest change the auto-tuner may apply per update.
     * @param v raw text from the Step input, parsed by saveField()
     */
    public void setUdpPeerSentmessagescleantimeStep(String v) { _formValues.put("udpPeerSentmessagescleantimeStep", v); }

    /**
     * <p>Form-field prefix for a tunable param, used by TuningHelper to render the
     * row's input names so they match the setters in this class.
     * <p>A parameter the table does not name gets a generated prefix rather than null, so
     * every parameter the Tuner registers is editable: the table is maintained by hand and
     * the Tuner's list is not, and a parameter that fell out of it rendered as a read-only
     * row with an empty Auto column - six of them on a live router, including two whose
     * values the Tuner had already moved well away from their defaults.
     * @param prop the Tuner param name
     * @return the prefix, never null
     */
    public static String getFormPrefix(String prop) {
        return tunableFor(prop).prefix;
    }

    /**
     * <p>Save a single field if it is a valid integer.
     * @param changes map of property key to value
     * @param param the tunable property name
     * @param field the suffix, e.g. Min, Max, Step, Default
     * @param value the submitted form value, or null if absent
     */
    private void saveField(Map<String, String> changes, String param, String field,
                           String value) {
        if (value == null || value.isEmpty())
            return;
        int parsed;
        try {
            parsed = Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            addFormError(_t("Invalid value") + ": " + param + "." + field + " = " + value);
            return;
        }
        String key = param + "." + field.toLowerCase(Locale.US);
        changes.put(key, String.valueOf(parsed));
    }

    /**
     * <p>Apply an auto-tuning override.
     * @param tuner the Tuner the override is written to
     * @param paramName the Tuner param name
     * @param value form value: "-1" = auto, numeric = manual lock
     */
    private void applyOverride(Tuner tuner, String paramName, String value) {
        if (value == null || value.isEmpty())
            return;
        try {
            int v = Integer.parseInt(value.trim());
            tuner.setOverride(paramName, v);
        } catch (NumberFormatException e) {
            // ignore
        }
    }

    /**
     * <p>Get the Tuner instance via the UDP transport.
     * @return the UDP transport's {@link Tuner}, or null if the router context,
     *         comm system, or UDP transport is not available
     */
    private Tuner getTuner() {
        if (_context == null) return null;
        CommSystemFacade cs = _context.commSystem();
        if (cs == null) return null;
        SortedMap<String, Transport> transports = cs.getTransports();
        Transport udp = transports.get(UDPTransport.STYLE);
        if (udp instanceof UDPTransport)
            return ((UDPTransport) udp).getTuner();
        return null;
    }

    protected void processForm() {
        if (_action == null)
            return;

        // Restore Defaults: reset all params to factory defaults
        if (_action.equals(_t("Restore Defaults"))) {
            Tuner tuner = getTuner();
            if (tuner != null) {
                tuner.restoreDefaults();
                addFormNotice(_t("All parameters restored to factory defaults"));
            } else {
                addFormNotice(_t("Auto-Tuning is not available"));
            }
            return;
        }

        if (!_action.equals(_t("Save")))
            return;

        Tuner tuner = getTuner();
        List<Tunable> tunables = editableTunables(tuner);
        Map<String, String> changes = collectChanges(tunables);

        // Process auto-tuning overrides (checkbox toggle)
        if (tuner != null) {
            for (Map.Entry<String, String> entry : collectOverrides(tunables).entrySet())
                applyOverride(tuner, entry.getKey(), entry.getValue());
        }

        if (!changes.isEmpty()) {
            if (tuner != null) {
                Tuner.AutotuneConfig autotune = tuner.getAutotune();
                for (Map.Entry<String, String> entry : changes.entrySet()) {
                    autotune.setProperty(entry.getKey(), entry.getValue());
                }
                autotune.forceSave();
                addFormNotice(_t("Tuning ranges saved — changes take effect immediately"));
            } else {
                addFormNotice(_t("No changes to save"));
            }
        } else if (tuner != null) {
            addFormNotice(_t("Tuning overrides applied"));
        } else {
            addFormNotice(_t("No changes to save"));
        }
    }
}
