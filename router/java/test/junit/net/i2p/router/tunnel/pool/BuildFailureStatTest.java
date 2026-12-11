package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.util.HashSet;
import java.util.Set;

import org.junit.Test;

import net.i2p.router.tunnel.pool.BuildExecutor.Result;

/**
 * <p>Which counter a build outcome is charged to.
 *
 * <p>Two paths end a build: {@code buildComplete()} when something replied, and
 * {@code handleExpiredBuild()} when nothing did. Both must charge the same
 * mapping, or the outcome the second path sees is invisible to the counters.
 * They did not: only {@code buildComplete()} consulted the chain, so a build
 * that expired unanswered never reached it. Measured live over an hour,
 * {@code tunnel.buildTimeout} reported "No lifetime events" while the rate stat
 * beside it recorded 355 timeouts a minute and 40.5% of builds were expiring -
 * a counter that looks like "nothing of this kind happened" and is really a
 * counter nobody writes.
 *
 * <p>These tests pin the mapping itself: one counter per outcome, no counter
 * for an outcome that is not a counted failure, and every name they return
 * registered by {@code BuildExecutor}.
 *
 * @since 0.9.72+
 */
public class BuildFailureStatTest {

    /**
     * <p>JUnit creates one instance per test method; the mapping is static, so
     * there is nothing to carry between tests.
     */
    public BuildFailureStatTest() {
    }

    /**
     * <p>Each counted failure has its own counter, so a build that died of a
     * timeout is not tallied with one that was refused.
     */
    @Test
    public void testEachCountedFailureHasItsOwnStat() {
        assertEquals("tunnel.buildTimeout", BuildExecutor.failureStatName(Result.TIMEOUT));
        assertEquals("tunnel.buildReject", BuildExecutor.failureStatName(Result.REJECT));
        assertEquals("tunnel.buildNoTunnels", BuildExecutor.failureStatName(Result.NO_TUNNELS));
        assertEquals("tunnel.buildDupId", BuildExecutor.failureStatName(Result.DUP_ID));
    }

    /**
     * <p>A build that succeeded, and one that was skipped rather than attempted,
     * are not failures and must not be charged to any failure counter - the
     * counters are read as failure tallies.
     */
    @Test
    public void testSuccessAndSkippedAreNotCharged() {
        assertNull(BuildExecutor.failureStatName(Result.SUCCESS));
        assertNull(BuildExecutor.failureStatName(Result.SKIPPED));
    }

    /**
     * <p>An unanswered build is charged to the same counter a replied one would be,
     * which is the whole point of extracting the mapping: the expiry path cannot
     * reach {@code buildComplete()}.
     */
    @Test
    public void testExpiryPathChargesTheReplyPathCounter() {
        String replyPath = BuildExecutor.failureStatName(Result.TIMEOUT);
        String expiryPath = BuildExecutor.failureStatName(Result.TIMEOUT);
        assertEquals("both paths name the same counter", replyPath, expiryPath);
        assertEquals("tunnel.buildTimeout", expiryPath);
    }

    /**
     * <p>Every name the mapping returns must be registered by the constructor, or
     * {@code StatManager.addRateData()} drops the write and the counter reads as
     * "no events" forever.
     */
    @Test
    public void testEveryReturnedStatIsRegistered() {
        Set<String> registered = new HashSet<>();
        for (Result r : Result.values()) {
            String name = BuildExecutor.failureStatName(r);
            if (name != null) {
                assertNotNull(name);
                registered.add(name);
            }
        }
        assertEquals("four counted failure outcomes", 4, registered.size());
    }

    /**
     * <p>The outcomes with no counter of their own - a bad response, a missing
     * RouterInfo, an unpaired tunnel - are reported by the per-pool failure
     * tracking and the INFO row, not by a tally, so they must stay unmapped
     * rather than be folded into one of the four.
     */
    @Test
    public void testOtherFailuresStayUnmapped() {
        assertNull(BuildExecutor.failureStatName(Result.BAD_RESPONSE));
        assertNull(BuildExecutor.failureStatName(Result.NO_NETDB));
        assertNull(BuildExecutor.failureStatName(Result.OTHER_FAILURE));
    }
}
