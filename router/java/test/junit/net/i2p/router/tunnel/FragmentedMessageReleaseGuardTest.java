package net.i2p.router.tunnel;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import net.i2p.router.RouterContext;

import org.junit.BeforeClass;
import org.junit.Test;

/**
 * A released reassembly keeps reporting itself as released.
 *
 * <p>Every guard in the class - read the size, write it out, hand the bytes over,
 * release again - treats a positive "released after" as the fact that the
 * fragment buffers have gone back to the cache. That value was the message's
 * lifetime at release, which is zero for a message released in the same
 * millisecond it began, the ordinary case for a message that fits in one
 * fragment. The guards then read as "still held": the buffers were handed out a
 * second time while some other message already owned them, and a second release
 * went unnoticed instead of tripping.
 *
 * @since 0.9.72+
 */
public class FragmentedMessageReleaseGuardTest {

    /** <p>Context for the messages under test. */
    private static RouterContext _ctx;

    /**
     * <p>Runs the release-marker cases; JUnit instantiates one of these per
     * test.
     */
    public FragmentedMessageReleaseGuardTest() {}

    /**
     * <p>A context with no router, enough to build a reassembly buffer.
     */
    @BeforeClass
    public static void globalSetUp() {
        _ctx = new RouterContext(null);
    }

    /**
     * An in-progress reassembly reports no release yet.
     */
    @Test
    public void testUnreleasedReportsNoRelease() {
        FragmentedMessage msg = new FragmentedMessage(_ctx, 11);
        assertTrue("an in-progress reassembly reported a release",
                   msg.getReleasedAfter() < 1);
    }

    /**
     * A reassembly released in the same millisecond it began still reports the
     * release, which is what every guard in the class reads.
     */
    @Test
    public void testSameMillisecondReleaseIsReported() {
        FragmentedMessage msg = new FragmentedMessage(_ctx, 12);
        msg.failed();
        assertTrue("a same-millisecond release read as still held",
                   msg.getReleasedAfter() >= 1);
    }

    /**
     * The released message hands back no bytes: the guard in toByteArray() sees
     * the release rather than re-reading buffers the cache has already reused.
     */
    @Test
    public void testReleasedMessageGivesNoBytes() {
        FragmentedMessage msg = new FragmentedMessage(_ctx, 13);
        msg.failed();
        assertNull("a released reassembly handed out its buffers again",
                   msg.toByteArray());
    }

    /**
     * Releasing twice is caught, which is how a double free by two different
     * owners surfaces at all.
     */
    @Test
    public void testSecondReleaseTrips() {
        FragmentedMessage msg = new FragmentedMessage(_ctx, 14);
        msg.failed();
        try {
            msg.failed();
            fail("a double release went unnoticed");
        } catch (RuntimeException re) {
            // expected
        }
    }
}
