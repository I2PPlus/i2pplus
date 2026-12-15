package net.i2p.router.web;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * <p>Tests that a declared graph group can actually be drawn.
 * <p>A group renders only when its member stats are being recorded, and recording is
 * driven by the {@code stat.summaries} spec - whose default is {@link
 * GraphGenerator#DEFAULT_DATABASES} - not by {@link GraphGroups}. A frame was added
 * naming two stats that appeared in no spec at all, so it rendered as a page with no
 * title and no series and never appeared in the graph list, while every check over the
 * group table stayed green. This is the ratchet that keeps that from recurring: every
 * member of every group is either tracked by default or named in {@link
 * #UNTRACKED_BASELINE}, which records the gap that already existed when the rule was
 * written.
 *
 * @since 0.9.72+
 */
public class GraphGroupsStatConformanceTest {

    /**
     * <p>Group members that are not in {@link GraphGenerator#DEFAULT_DATABASES}, as they
     * stood when this rule was written. Each is graphable only if the operator lists it
     * in {@code stat.summaries}; several cannot be listed at all, because a spec token is
     * {@code statName.period} and a name ending in a non-numeric suffix
     * ({@code peer.latencyBaseline.NTCP}, {@code codel.OBGW.drop.0}) has no period to
     * strip. A new group must therefore ship its members in the default spec rather than
     * join this list.
     */
    private static final Set<String> UNTRACKED_BASELINE = Collections.unmodifiableSet(
        new LinkedHashSet<>(Arrays.asList(
            "peer.profileCount", "peer.storedProfileCount",
            "ntcp.pumperLoopsPerSecond", "ntcp.pumperIdleLoops",
            "jobQueue.jobRun", "jobQueue.jobRunSlow",
            "jobQueue.queuedJobs", "jobQueue.readyJobs",
            "jobQueue.runnerScaleUp", "jobQueue.runnerScaleDown",
            "jobQueue.scaleUpEvents", "jobQueue.scaleDownEvents",
            "tunnel.receiveRejectionProbabalistic", "tunnel.receiveRejectionTransient",
            "tunnel.buildBanHit", "tunnel.buildBanFiltered",
            "netDb.successTime", "netDb.failedTime",
            "udp.avgRTO", "udp.avgEffectiveRTO",
            "udp.inboundEstablishTime", "udp.outboundEstablishTime",
            "ntcp.inboundEstablishTime", "ntcp.outboundEstablishTime",
            "peer.latencyBaseline.NTCP", "peer.latencyBaseline.SSU",
            "peer.latencySamples.NTCP", "peer.latencySamples.SSU",
            "tunnel.cache.inboundGateways", "tunnel.cache.outboundGateways",
            "tunnel.participating InBps", "tunnel.participating OutBps",
            "codel.OBGW.drop.0", "codel.OBGW.drop.100",
            "crypto.MLKEMUsed", "crypto.XDHUsed",
            "crypto.MLKEMEmpty", "crypto.XDHEmpty",
            "bwLimiter.inboundDelayedTime", "bwLimiter.outboundDelayedTime",
            "bwLimiter.pendingInboundRequests", "bwLimiter.pendingOutboundRequests",
            "client.leaseSetFoundRemoteTime", "client.leaseSetFailedRemoteTime",
            "inNetPool.dropped", "inNetPool.duplicate",
            "client.dispatchNoACK", "client.requestLeaseSetDropped")));

    /**
     * <p>The stat names the default spec tracks, with each token's period suffix removed.
     *
     * @return the stat names graphed when {@code stat.summaries} is unset
     */
    private static Set<String> trackedStats() {
        Set<String> names = new HashSet<>();
        for (String token : GraphGenerator.DEFAULT_DATABASES.split(",")) {
            int split = token.lastIndexOf('.');
            if (split > 0 && split + 1 < token.length()) {
                names.add(token.substring(0, split));
            }
        }
        return names;
    }

    /** <p>Runs the rules; they hold no state. */
    public GraphGroupsStatConformanceTest() {}

    /**
     * <p>No group may name a stat the default spec does not record, unless the gap is
     * written down in the baseline. This is the check that the server-handler frame
     * failed: it was declared, titled and subsystem-tagged, and drew nothing.
     */
    @Test
    public void everyGroupMemberIsTrackedOrBaselined() {
        Set<String> tracked = trackedStats();
        Set<String> unlisted = new LinkedHashSet<>();
        for (String group : GraphGroups.groupIds()) {
            for (String member : GraphGroups.members(group)) {
                if (!tracked.contains(member) && !UNTRACKED_BASELINE.contains(member)) {
                    unlisted.add(group + " -> " + member);
                }
            }
        }
        assertTrue("group members no spec tracks: " + unlisted, unlisted.isEmpty());
    }

    /**
     * <p>The frame this rule was written for, pinned directly: both of its series are
     * recorded by default, and it still draws two of them.
     */
    @Test
    public void theServerHandlerLoadFrameIsTracked() {
        // A group whose members are never recorded renders as an empty page, so the
        // members have to be in the default spec, not merely declared in a group.
        Set<String> tracked = trackedStats();
        for (String member : GraphGroups.members("i2ptunnelServerLoad")) {
            assertTrue("not tracked by default: " + member, tracked.contains(member));
        }
        assertEquals("the frame draws two series", 2,
                     GraphGroups.members("i2ptunnelServerLoad").size());
    }

    /**
     * <p>Every token of the default spec is {@code statName.period} with a numeric
     * period, because a token that is not gets dropped at every sync tick without a
     * word about it.
     */
    @Test
    public void everyTrackedTokenCarriesANumericPeriod() {
        // parseSpecs() skips a token whose last dot does not start a number, so such a
        // token would sit in the default spec and be silently dropped at every sync tick.
        for (String token : GraphGenerator.DEFAULT_DATABASES.split(",")) {
            int split = token.lastIndexOf('.');
            assertTrue("malformed spec token: " + token, split > 0 && split + 1 < token.length());
            String period = token.substring(split + 1);
            assertTrue("non-numeric period in spec token: " + token, period.matches("\\d+"));
        }
    }

    /**
     * <p>A baseline entry that has since become tracked is stale bookkeeping, and stale
     * entries hide the one gap that still needs fixing.
     */
    @Test
    public void theBaselineHoldsOnlyUntrackedStats() {
        Set<String> tracked = trackedStats();
        Set<String> stale = new LinkedHashSet<>();
        for (String member : UNTRACKED_BASELINE) {
            if (tracked.contains(member)) {stale.add(member);}
        }
        assertTrue("baseline entries now tracked: " + stale, stale.isEmpty());
    }
}
