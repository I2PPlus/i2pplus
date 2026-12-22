package net.i2p.router.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import org.junit.Assume;
import org.junit.Test;

import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.stat.Rate;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;

/**
 * <p>The counter for a send whose receipt never came back.
 *
 * <p>This is the largest failure class in a live router's log and it had no
 * counter: 300-870 {@code Send FAIL … Best effort send failed} rows a minute,
 * every one of them 55 seconds after the send, and the rows beside them are debug
 * and throttled per destination, so on a stock router with INFO logging the class
 * reports nothing at all. The lease path verdict is judged against exactly this
 * population, so without a counter neither the problem nor the fix can be read.
 *
 * <p>The sample written is the time waited, not a count, so the average is the
 * wait the router is actually holding a send for - the number that says whether
 * the reply floor, not the peer, is what a stalled transfer is waiting on.
 *
 * @since 0.9.72+
 */
public class ReplyTimeoutStatTest {

    /**
     * <p>JUnit creates one instance per test method; the state under test is the
     * context's stat manager, not this instance.
     */
    public ReplyTimeoutStatTest() {
    }

    /**
     * <p>The startup registration creates the counter, and a write to it is
     * counted. Registration without a counted write, or a write with no
     * registration, both report nothing.
     */
    @Test
    public void theTimeoutCounterIsCreatedAndCounted() {
        RouterContext ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", ctx != null);
        OutboundClientMessageOneShotJob.init(ctx);
        StatManager stats = ctx.statManager();
        String name = OutboundClientMessageOneShotJob.STAT_REPLY_TIMEOUT;
        RateStat stat = stats.getRate(name);
        assertNotNull(name + " must be registered, or addRateData() drops it silently", stat);
        long before = stat.getLifetimeEventCount();
        stats.addRateData(name, 55_008L);
        assertEquals("the sample written to it must be counted", before + 1,
                     stat.getLifetimeEventCount());
    }

    /**
     * <p>The sample is the time waited, so the average reads as a duration and a
     * 55s wait is visible as 55s. A counter that only counted events would show
     * that sends timed out without saying how long each one held a job.
     */
    @Test
    public void theSampleCarriesTheTimeWaited() {
        RouterContext ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", ctx != null);
        OutboundClientMessageOneShotJob.init(ctx);
        StatManager stats = ctx.statManager();
        String name = OutboundClientMessageOneShotJob.STAT_REPLY_TIMEOUT;
        stats.addRateData(name, 55_008L);
        RateStat stat = stats.getRate(name);
        assertNotNull(stat);
        Rate rate = stat.getRate(RateConstants.ONE_MINUTE);
        assertNotNull("the 60s window the console graphs this stat in", rate);
        assertEquals("the wait, in ms, is the value written", 55_008D,
                     rate.getCurrentTotalValue(), 0.5);
        assertEquals("one send timed out", 1, rate.getCurrentEventCount());
    }

    /**
     * <p>The name the write site uses is the one the console and the audit trail
     * cite, so a rename on one side cannot turn the counter back into a phantom.
     */
    @Test
    public void theStatNameIsTheOneInTheAuditTrail() {
        assertEquals("client.replyTimeout",
                     OutboundClientMessageOneShotJob.STAT_REPLY_TIMEOUT);
    }
}
