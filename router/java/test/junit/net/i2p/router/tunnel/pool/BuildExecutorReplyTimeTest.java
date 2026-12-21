package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.EnumSet;
import java.util.Set;

import org.junit.Test;

/**
 * <p>Which build outcomes carry a real reply time.
 *
 * <p>{@code tunnel.buildReplyTime} exists because the deadline a build is given was
 * the only number on the router about build latency. A measured 22-minute ring logged
 * 96 builds answered after their deadline - 20 to 57 seconds against 15 to 30 second
 * deadlines - and the wait appeared only in the row that complains about it, while
 * {@code tunnel.buildRequestTime} reported 0.559 ms because it samples the dispatch,
 * not the wait.
 *
 * <p>The partition is the whole content of the stat. A timeout's wait <em>is</em> the
 * deadline, so publishing timeouts puts the deadline into the distribution of reply
 * times and then reads that distribution as evidence about the deadline - the
 * circularity that let a 10 s request timeout coexist with 57 s replies unnoticed.
 *
 * <p>The helper is pure, so no router is required.
 *
 * @since 0.9.72+
 */
public class BuildExecutorReplyTimeTest {

    /** <p>Runs the outcome cases; it holds no state. */
    public BuildExecutorReplyTimeTest() {}

    /** <p>Outcomes where a peer answered, so the wait is a reply time. */
    private static final Set<BuildExecutor.Result> ANSWERED = EnumSet.of(
            BuildExecutor.Result.SUCCESS, BuildExecutor.Result.REJECT,
            BuildExecutor.Result.BAD_RESPONSE, BuildExecutor.Result.DUP_ID,
            BuildExecutor.Result.LATE_ANSWER);

    /** <p>Outcomes with no answer: expired, or never dispatched. */
    private static final Set<BuildExecutor.Result> UNANSWERED = EnumSet.of(
            BuildExecutor.Result.TIMEOUT, BuildExecutor.Result.NO_TUNNELS,
            BuildExecutor.Result.NO_NETDB, BuildExecutor.Result.SKIPPED,
            BuildExecutor.Result.OTHER_FAILURE);

    /**
     * <p>Every outcome is in exactly one camp, and a new {@code Result} value cannot
     * quietly fall into "unanswered" - a build that starts answering and is not added
     * here stops reaching the stat, which is the failure mode that made this stat
     * unnecessary in the first place.
     */
    @Test
    public void everyOutcomeIsClassifiedExactlyOnce() {
        for (BuildExecutor.Result result : BuildExecutor.Result.values()) {
            boolean inAnswered = ANSWERED.contains(result);
            boolean inUnanswered = UNANSWERED.contains(result);
            assertTrue(result + " must be in one camp", inAnswered ^ inUnanswered);
            assertEquals(result + " classification", inAnswered,
                         BuildExecutor.answersABuild(result));
        }
        assertEquals("the two camps cover the enum",
                     BuildExecutor.Result.values().length,
                     ANSWERED.size() + UNANSWERED.size());
    }

    /**
     * <p>A timeout is the deadline, not a reply. It is the one outcome that would
     * poison the stat: the deadline is derived from build latency, and feeding it back
     * in as a measured reply is how a 10 s timeout survives 57 s of actual replies.
     */
    @Test
    public void aTimeoutIsNotAReply() {
        assertFalse(BuildExecutor.answersABuild(BuildExecutor.Result.TIMEOUT));
        assertFalse(BuildExecutor.answersABuild(BuildExecutor.Result.NO_TUNNELS));
        assertFalse(BuildExecutor.answersABuild(BuildExecutor.Result.NO_NETDB));
        assertFalse(BuildExecutor.answersABuild(BuildExecutor.Result.SKIPPED));
    }

    /**
     * <p>A late answer is the most important reply time in the distribution, not an
     * edge case to exclude: it is the half the expiry scan charged as a timeout first,
     * and it is the population the deadline is wrong about.
     */
    @Test
    public void aLateAnswerIsAReply() {
        assertTrue(BuildExecutor.answersABuild(BuildExecutor.Result.LATE_ANSWER));
        assertTrue(BuildExecutor.answersABuild(BuildExecutor.Result.SUCCESS));
        // a refusal is an answer - the peer replied, quickly
        assertTrue(BuildExecutor.answersABuild(BuildExecutor.Result.REJECT));
    }

    /**
     * <p>Independent of the pool-failure rule. A REJECT is an answer and not a pool
     * failure; a TIMEOUT is a pool failure and not an answer. Pinning the two
     * independences stops one list being edited to serve both purposes.
     */
    @Test
    public void answeringIsNotTheSameAsFailingAPool() {
        assertTrue(BuildExecutor.answersABuild(BuildExecutor.Result.REJECT));
        assertFalse(BuildExecutor.countsAsPoolFailure(BuildExecutor.Result.REJECT));
        assertFalse(BuildExecutor.answersABuild(BuildExecutor.Result.TIMEOUT));
        assertTrue(BuildExecutor.countsAsPoolFailure(BuildExecutor.Result.TIMEOUT));
    }
}
