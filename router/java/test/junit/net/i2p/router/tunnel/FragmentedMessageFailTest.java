package net.i2p.router.tunnel;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import net.i2p.router.RouterContext;
import net.i2p.util.SimpleTimer2;

import org.junit.BeforeClass;
import org.junit.Test;

/**
 * Failing a fragmented message releases what it holds and disarms the timer
 * that was watching it, so the timer cannot release the same buffers twice.
 *
 * <p>The expiry timer is armed when the first fragment arrives and releases the
 * message when it fires. A caller that fails the message first - a drop, an
 * eviction - leaves that timer armed, and when it fires it releases the message
 * again. Releasing twice hands the same cache buffers back twice, which is how
 * a tunnel buffer ends up in two messages at once, so failed() cancels the
 * timer it is disarming.
 *
 * @since 0.9.72+
 */
public class FragmentedMessageFailTest {

    /** <p>Context for the messages under test. */
    private static RouterContext _ctx;

    /**
     * <p>Runs the fragment-failure cases; JUnit instantiates one of these per
     * test.
     */
    public FragmentedMessageFailTest() {}

    /**
     * <p>A context with no router, enough for a message and its timer handle.
     */
    @BeforeClass
    public static void globalSetUp() {
        _ctx = new RouterContext(null);
    }

    /**
     * A failed message has given back what it held.
     */
    @Test
    public void testFailedReleasesTheFragments() {
        FragmentedMessage msg = new FragmentedMessage(_ctx, 1);
        msg.failed();
        assertTrue("failed() left the fragments unreleased", msg.getReleasedAfter() > 0);
    }

    /**
     * Failing the message disarms the expiry timer watching it, so the timer
     * cannot fire afterwards and release the message a second time.
     */
    @Test
    public void testFailedDisarmsTheExpiryTimer() {
        FragmentedMessage msg = new FragmentedMessage(_ctx, 2);
        msg.setExpireEvent(new SimpleTimer2.TimedEvent(_ctx.simpleTimer2()) {
            @Override
            public void timeReached() { /* the expiry pass, not run here */ }
        });
        msg.failed();
        assertNull("the expiry timer stayed armed through failed()", msg.getExpireEvent());
    }

    /**
     * Releasing an already released message is still an error worth stopping on,
     * and the timer is disarmed before that release is attempted, so the failure
     * cannot leave an armed timer to produce a second one.
     */
    @Test
    public void testTimerStaysDisarmedThroughARejectedRelease() {
        FragmentedMessage msg = new FragmentedMessage(_ctx, 3);
        msg.failed();
        msg.setExpireEvent(expiryEvent());
        try {
            msg.failed();
            fail("a double release went unnoticed");
        } catch (RuntimeException re) {
            // expected
        }
        assertNull("the timer survived the rejected release", msg.getExpireEvent());
    }

    /**
     * <p>An expiry timer handle that does nothing when it fires.
     *
     * @return an unscheduled event, never null
     */
    private static SimpleTimer2.TimedEvent expiryEvent() {
        return new SimpleTimer2.TimedEvent(_ctx.simpleTimer2()) {
            @Override
            public void timeReached() { /* the expiry pass, not run here */ }
        };
    }
}
