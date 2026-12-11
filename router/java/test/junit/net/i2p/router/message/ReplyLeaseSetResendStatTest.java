package net.i2p.router.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import org.junit.Assume;
import org.junit.Test;

import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;

/**
 * <p>The counter for a reply LeaseSet the peer never acknowledges.
 *
 * <p>The resend itself is the retry working, so its log line dropped to debug and
 * the stat beside it is what keeps the volume visible - 520 rows in 28 minutes
 * for about 20 destinations on one live router. The write site said the count
 * stayed visible in the stat; it did not, because nothing created the stat, and
 * {@link StatManager#addRateData(String, long)} drops a sample for an unknown
 * name with a DEBUG line at most.
 *
 * @since 0.9.72+
 */
public class ReplyLeaseSetResendStatTest {

    /**
     * <p>JUnit creates one instance per test method; the state under test is the
     * context's stat manager, not this instance.
     */
    public ReplyLeaseSetResendStatTest() {
    }

    /**
     * <p>The startup registration creates the counter, and a write to it is
     * counted. Registration without a counted write, or a write with no
     * registration, both report nothing.
     */
    @Test
    public void theResendCounterIsCreatedAndCounted() {
        RouterContext ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", ctx != null);
        OutboundClientMessageOneShotJob.init(ctx);
        StatManager stats = ctx.statManager();
        String name = OutboundClientMessageOneShotJob.STAT_REPLY_LEASESET_RESEND;
        RateStat stat = stats.getRate(name);
        assertNotNull(name + " must be registered, or addRateData() drops it silently", stat);
        long before = stat.getLifetimeEventCount();
        stats.addRateData(name, 1);
        assertEquals("the sample written to it must be counted", before + 1,
                     stat.getLifetimeEventCount());
    }

    /**
     * <p>The name the write site uses is the one the console and the audit trail
     * cite, so a rename on one side cannot turn the counter back into a phantom.
     */
    @Test
    public void theStatNameIsTheOneInTheAuditTrail() {
        assertEquals("client.replyLeaseSetResend",
                     OutboundClientMessageOneShotJob.STAT_REPLY_LEASESET_RESEND);
    }
}
