package net.i2p.router.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.Test;

import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;

/**
 * <p>The counter for a stall mark the router refused to act on.
 *
 * <p>A destination is marked stalled and its sends move to another outbound tunnel -
 * unless our own advertised LeaseSet is materially short, in which case the reply
 * path back to us is the part that is broken and a new outbound tunnel reorders a
 * stream that may already be receiving data. That gate returns a no-mark and logs
 * nothing, so on a live router 1,586 rotation rows sat beside 20 short-LeaseSet rows
 * and nothing said how many rotations the gate had withheld, or whether it was
 * withholding too many.
 *
 * <p>The counter is declared required, not plain: {@code createRateStat()} registers
 * nothing unless {@code stat.full} is set and its default is false, so a plain
 * declaration is invisible on exactly the stock router this is meant to measure.
 *
 * @since 0.9.72+
 */
public class StallRotationSuppressionStatTest {

    /**
     * <p>JUnit creates one instance per test method; the state under test is the
     * context's stat manager, not this instance.
     */
    public StallRotationSuppressionStatTest() {
    }

    /**
     * <p>The startup registration creates the counter and a write to it is counted.
     * <p>A write to a name nobody created is dropped without a trace, which is how
     * the counter beside it reported nothing while its log line said the count was
     * visible in the stat.
     */
    @Test
    public void theSuppressionCounterIsCreatedAndCounted() {
        RouterContext ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", ctx != null);
        OutboundClientMessageOneShotJob.init(ctx);
        StatManager stats = ctx.statManager();
        String name = OutboundClientMessageOneShotJob.STAT_SEND_STALL_ROTATE_HELD;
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
        assertEquals("client.sendStallRotateHeld",
                     OutboundClientMessageOneShotJob.STAT_SEND_STALL_ROTATE_HELD);
    }

    /**
     * <p>It sits with the two rotation counters it qualifies, so the three read as
     * one measurement: rotations taken, rotations that found nowhere to go, and
     * rotations the short-LeaseSet gate refused to ask for.
     */
    @Test
    public void itSitsBesideTheRotationCountersItQualifies() {
        RouterContext ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", ctx != null);
        OutboundClientMessageOneShotJob.init(ctx);
        StatManager stats = ctx.statManager();
        String[] family = {"client.sendStallRotate", "client.sendStallRotateNone",
                           OutboundClientMessageOneShotJob.STAT_SEND_STALL_ROTATE_HELD};
        for (String name : family) {
            RateStat stat = stats.getRate(name);
            assertNotNull(name + " must exist for the family to read as one number", stat);
            assertEquals(name + " must sit with the other send-path counters",
                         "ClientMessages", stat.getGroupName());
        }
    }

    /**
     * <p>The description says what was withheld and why, and names its unit, so an
     * enumerating consumer does not have to guess what a bare count is a count of.
     */
    @Test
    public void theDescriptionNamesWhatWasHeld() {
        RouterContext ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", ctx != null);
        OutboundClientMessageOneShotJob.init(ctx);
        RateStat stat = ctx.statManager()
                          .getRate(OutboundClientMessageOneShotJob.STAT_SEND_STALL_ROTATE_HELD);
        assertNotNull(stat);
        String description = stat.getDescription();
        assertTrue("description must name the unit: " + description,
                   description.endsWith("(count)"));
        assertTrue("description must say what was held: " + description,
                   description.toLowerCase().contains("lease") &&
                   description.toLowerCase().contains("stall"));
    }
}
