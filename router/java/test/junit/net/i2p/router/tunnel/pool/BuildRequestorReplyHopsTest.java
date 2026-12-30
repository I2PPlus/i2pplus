package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import org.junit.Test;

import net.i2p.router.TunnelInfo;

/**
 * <p>The reply-path segment of a build row. A build request row is one of the most
 * common rows in the log, and "Reply via 1 hops" reads as a defect in the router
 * rather than in the sentence, so the plural is pinned here for both build
 * paths.
 */
public class BuildRequestorReplyHopsTest {

    /**
     * <p>Runs the reply-path cases; {@link BuildRequestor#replyHops} is a static of its
     * argument, so the instance carries no state.
     */
    public BuildRequestorReplyHopsTest() {}

    private static TunnelInfo tunnel(int length) {
        TunnelInfo info = mock(TunnelInfo.class);
        when(info.getLength()).thenReturn(length);
        return info;
    }

    /** <p>No paired inbound tunnel means the reply does not come back over one. */
    @Test
    public void testNoPairedTunnelSaysNone() {
        assertEquals("None", BuildRequestor.replyHops(null));
    }

    /** <p>One hop is singular - the case the old form got wrong. */
    @Test
    public void testOneHopIsSingular() {
        assertEquals("1 hop", BuildRequestor.replyHops(tunnel(1)));
    }

    /** <p>Two and more are plural, and the number is the tunnel's own length. */
    @Test
    public void testMoreThanOneHopIsPlural() {
        assertEquals("2 hops", BuildRequestor.replyHops(tunnel(2)));
        assertEquals("7 hops", BuildRequestor.replyHops(tunnel(7)));
    }
}
