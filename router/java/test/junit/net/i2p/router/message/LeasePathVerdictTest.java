package net.i2p.router.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.Test;

import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;

/**
 * <p>When a reused lease is judged to have gone quiet.
 *
 * <p>The receipt a send waits for runs to 55 seconds even when the client asked
 * for an 8 second window, and until that wait ends the per-pair lease cache is
 * untouched - the lease, not the outbound tunnel, being the leg the dispatch hands
 * the message to. Measured on a live router: a message window of 8s followed by
 * {@code Send FAIL … after 55008ms -> Best effort send failed}, 300-870 times a
 * minute, with one destination holding 72,776 lease-cache hits in four minutes
 * while its pool pruned, rejected and topped up tunnels continuously. Every
 * retransmit in that minute rode the same dead leg.
 *
 * <p>The rule these pin is that the path is judged at the client's own deadline
 * while the message keeps its full wait, and that a leg judged once is not judged
 * again on the same send.
 *
 * @since 0.9.72+
 */
public class LeasePathVerdictTest {

    /** <p>Base time for the fixtures, far from 0 so a zero default cannot pass. */
    private static final long START = 1_700_000_000_000L;

    /** <p>The client's own window for the message, the 8s measured on a live router. */
    private static final long WINDOW = 8_000L;

    /** <p>The receipt wait, {@code REPLY_TIMEOUT_MS_MIN} past the start. */
    private static final long REPLY_WAIT = 55_000L;

    /**
     * <p>Runs the cases. Each builds its own values, so the fixture holds nothing.
     */
    public LeasePathVerdictTest() {
    }

    /**
     * <p>The case that started this: a receipt was asked for, the lease was reused,
     * and the client's window ends 47 seconds before the receipt wait does. The
     * lease is judged at the client's deadline.
     */
    @Test
    public void reusedLeaseIsJudgedAtTheClientsDeadline() {
        assertTrue("8s window, 55s receipt wait",
                   OutboundClientMessageOneShotJob.pathVerdictWanted(true, true,
                                                                     START + WINDOW,
                                                                     START + REPLY_WAIT));
    }

    /**
     * <p>A send that asked for no receipt has nothing that can be late, so it must
     * not judge the leg it rode - that would rotate a healthy stream's lease on
     * every send.
     */
    @Test
    public void sendWithoutAReceiptRequestJudgesNothing() {
        assertFalse(OutboundClientMessageOneShotJob.pathVerdictWanted(false, true,
                                                                     START + WINDOW,
                                                                     START + REPLY_WAIT));
    }

    /**
     * <p>A lease picked for this send has not had a chance to answer yet. Judging
     * it on its first silence would move a working stream off its leg every round
     * trip, so the second consecutive unacked send is the one that rotates.
     */
    @Test
    public void freshlyPickedLeaseIsNotJudged() {
        assertFalse(OutboundClientMessageOneShotJob.pathVerdictWanted(true, false,
                                                                     START + WINDOW,
                                                                     START + REPLY_WAIT));
    }

    /**
     * <p>When the client's window and the receipt wait end together, the reply
     * timeout already fails the send and clears the caches; a verdict on the same
     * instant changes nothing.
     */
    @Test
    public void verdictIsSkippedWhenTheReplyTimeoutAlreadyReachesFirst() {
        assertFalse("60s window, 55s floor - the reply wait is the window",
                    OutboundClientMessageOneShotJob.pathVerdictWanted(true, true,
                                                                      START + 60_000L,
                                                                      START + 60_000L));
        assertFalse("and when the receipt wait ends before the window",
                    OutboundClientMessageOneShotJob.pathVerdictWanted(true, true,
                                                                      START + 60_000L,
                                                                      START + 30_000L));
    }

    /**
     * <p>The window is what the client asked for, so a short one is not treated as
     * an error: an 8s window still earns a verdict, and a 1s window earns one too,
     * as long as the receipt wait runs past it.
     */
    @Test
    public void anyWindowShorterThanTheReceiptWaitEarnsAVerdict() {
        assertTrue(OutboundClientMessageOneShotJob.pathVerdictWanted(true, true,
                                                                    START + 1_000L,
                                                                    START + REPLY_WAIT));
        assertTrue(OutboundClientMessageOneShotJob.pathVerdictWanted(true, true,
                                                                    START + REPLY_WAIT - 1,
                                                                    START + REPLY_WAIT));
    }

    /**
     * <p>The startup registration creates the counter and a write to it is counted.
     * <p>A write to a name nobody created is dropped without a trace, which is how
     * the counter beside this one reported nothing while its log line said the count
     * was visible in the stat.
     */
    @Test
    public void theVerdictCounterIsCreatedAndCounted() {
        RouterContext ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", ctx != null);
        OutboundClientMessageOneShotJob.init(ctx);
        StatManager stats = ctx.statManager();
        String name = OutboundClientMessageOneShotJob.STAT_LEASE_PATH_VERDICT;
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
        assertEquals("client.leasePathVerdict",
                     OutboundClientMessageOneShotJob.STAT_LEASE_PATH_VERDICT);
    }

    /**
     * <p>The counter is required, not plain: the plain form registers nothing unless
     * {@code stat.full} is set, and its default is false, so a plain declaration is
     * invisible on exactly the stock router this is meant to measure. A router
     * context with that property unset is that stock router.
     */
    @Test
    public void theCounterIsRegisteredWithoutStatFull() {
        RouterContext ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", ctx != null);
        assertFalse("a router context hides plain stats unless stat.full is set",
                    ctx.getBooleanProperty(StatManager.PROP_STAT_FULL));
        OutboundClientMessageOneShotJob.registerRateStats(ctx.statManager());
        assertNotNull("registered on a stock router",
                      ctx.statManager().getRate(OutboundClientMessageOneShotJob.STAT_LEASE_PATH_VERDICT));
    }
}
