package net.i2p.router.peermanager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

/**
 * <p>What a failed send does to a peer's capacity.
 *
 * <p>A peer whose last send to us failed was already penalised, and the extra penalty
 * meant for a failure under half an hour old was tested against the peer's last
 * <em>successful</em> send and then added instead of subtracted. For exactly the peers
 * it was written for - one that was answering us until a moment ago - the two terms
 * cancelled out: the failure cost nothing, the peer kept its full capacity, and it went
 * straight back into the pool that builds our tunnels.
 *
 * @since 0.9.72+
 */
public class CapacityCalculatorSendFailureTest {

    /** <p>A context with a stat manager, a clock, and room for peer profiles. */
    private static RouterContext _ctx;

    @BeforeClass
    public static void checkContext() {
        _ctx = RouterTestHelper.getContext();
    }

    /** <p>One minute, in ms. */
    private static final long MINUTE = 60*1000L;

    /** <p>How long ago a failure stops counting as recent. */
    private static final long RECENT_WINDOW = 30*60*1000L;

    /**
     * <p>Builds nothing - each test builds the profiles it compares.
     */
    public CapacityCalculatorSendFailureTest() {
    }

    /**
     * <p>A failure that is recent costs more than the same failure long ago, by exactly
     * the recent-failure penalty, whatever else the peer's history looks like.
     */
    @Test
    public void aRecentFailureCostsMoreThanAnOldOne() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        long now = _ctx.clock().now();
        long longAgo = now - 3*60*60*1000L;
        double oldFailure = capacity(longAgo, longAgo + MINUTE);
        double recentFailure = capacity(longAgo, now - MINUTE);
        assertEquals(CapacityCalculator.PENALTY_RECENT_SEND_FAIL,
                     oldFailure - recentFailure, 0.001);
    }

    /**
     * <p>The case the bug hid: we were sending to this peer successfully until a minute
     * ago, and then a send failed. The recent success must not buy back the penalty -
     * the peer costs at least the base send-failure penalty more than a peer that has
     * only ever answered us.
     */
    @Test
    public void aRecentSuccessDoesNotCancelAFailure() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        long now = _ctx.clock().now();
        double onlySuccesses = capacity(now - MINUTE, 0);
        double failedLast = capacity(now - 10*MINUTE, now - MINUTE);
        assertTrue("a failed peer scored " + failedLast + ", a clean peer " + onlySuccesses,
                   failedLast <= onlySuccesses - CapacityCalculator.PENALTY_LAST_SEND_FAIL);
    }

    /**
     * <p>A failure just outside the window is still a failure, and still costs the base
     * penalty: the window decides how much, not whether. Both sides are penalised, and
     * the difference between them is exactly the extra for being inside it.
     */
    @Test
    public void aFailureJustOutsideTheWindowStillCostsTheBasePenalty() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        long now = _ctx.clock().now();
        double never = capacity(0, 0);
        double inside = capacity(0, now - RECENT_WINDOW + MINUTE);
        double outside = capacity(0, now - RECENT_WINDOW - MINUTE);
        assertTrue("a failed peer scored " + outside + ", a peer never sent to " + never,
                   outside < never);
        assertEquals(CapacityCalculator.PENALTY_RECENT_SEND_FAIL, outside - inside, 0.001);
    }

    /**
     * <p>Capacity of one peer with the given send history.
     * <p>The profile carries one agreed-to tunnel build: a profile with no tunnel
     * history is never expanded, and an unexpanded one is answered with the neutral 1
     * before the send history is ever read. The capacity bonus then lifts the result
     * clear of the zero floor at the end of the calculation, where two peers both out
     * of range would otherwise score the same and the penalties would not show up in
     * the numbers.
     *
     * @param lastGood when the peer last answered a send of ours, 0 for never
     * @param lastBad when a send to it last failed, 0 for never
     * @return the calculated capacity
     */
    private static double capacity(long lastGood, long lastBad) {
        Hash peer = Hash.create(new byte[Hash.HASH_LENGTH]);
        TunnelHistory history = new TunnelHistory(_ctx, peer.toShortBase64());
        history.incrementAgreedTo();
        PeerProfile profile = new PeerProfile(_ctx, peer);
        profile.setTunnelHistory(history);
        profile.expandProfile();
        profile.setCapacityBonus(20);
        profile.setLastSendSuccessful(lastGood);
        profile.setLastSendFailed(lastBad);
        return CapacityCalculator.calc(profile);
    }
}
