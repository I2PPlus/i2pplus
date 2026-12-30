package net.i2p.router.tunnel.pool;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.tunnel.TCConfig;
import net.i2p.router.tunnel.TunnelCreatorConfig;
import org.junit.Test;

import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * <p>Tests for the build send-to-expiry correlation ID.
 *
 * <p>The point of the ID is that an expiring build can be joined to a specific
 * send, which is what makes "hop never answered" separable from "reply lost".
 * These tests pin the behaviour that makes the join possible and the two
 * mistakes that would silently destroy it: emitting a placeholder zero, and
 * labelling the value with a token this package already uses for a different ID.
 *
 * @since 0.9.71+
 */
public class BuildCorrelationIdTest {

    /**
     * <p>Runs the cases. Each one builds its own config, so the fixture
     * itself holds nothing.
     */
    public BuildCorrelationIdTest() {
    }

    /** <p>Longest prefix a 64-bit ID can occupy when rendered in decimal. */
    private static final int MAX_ID_CHARS = 20;

    /**
     * <p>Build a config with a stubbed pool.
     *
     * <p>The constructor only reads {@code getSettings().getDestinationNickname()},
     * so a mock pool with a real settings object is enough. No router context is
     * dereferenced on this path.
     *
     * @return a fresh three-hop outbound config with a null destination and a null router
     *         context, backed by the stubbed pool
     */
    private PooledTunnelCreatorConfig config() {
        TunnelPool pool = mock(TunnelPool.class);
        when(pool.getSettings()).thenReturn(new TunnelPoolSettings(false));
        return new PooledTunnelCreatorConfig(null, 3, false, null, pool);
    }

    /**
     * <p>A config that has never sent a build request reads as 0, the "not yet
     * sent" sentinel, rather than anything left over from the constructor.
     */
    @Test
    public void unsetIdReadsAsZero() {
        assertEquals("a config that has never sent must read 0, not a random value",
                     0L, config().getLastRequestMsgId());
    }

    /**
     * <p>A recorded ID is read back unchanged, so the expiry report names the same
     * message the send side logged.
     */
    @Test
    public void idRoundTrips() {
        PooledTunnelCreatorConfig cfg = config();
        cfg.setLastRequestMsgId(0x0123456789ABCDEFL);
        assertEquals(0x0123456789ABCDEFL, cfg.getLastRequestMsgId());
    }

    /**
     * <p>A retransmit replaces the ID of the attempt before it, because the build
     * that expires is the one that last went out.
     */
    @Test
    public void mostRecentSendWins() {
        PooledTunnelCreatorConfig cfg = config();
        cfg.setLastRequestMsgId(111L);
        cfg.setLastRequestMsgId(222L);
        assertEquals("a retry must replace the earlier attempt; the expiry report "
                     + "wants the send that actually went out",
                     222L, cfg.getLastRequestMsgId());
    }

    /**
     * <p>A send that reported no message ID (0) leaves the recorded ID alone, so a
     * real ID is never erased by a send we could not correlate.
     */
    @Test
    public void zeroSendDoesNotClobberRecordedId() {
        PooledTunnelCreatorConfig cfg = config();
        cfg.setLastRequestMsgId(4242L);
        cfg.setLastRequestMsgId(0L);
        assertEquals("getUniqueId() returning 0 must not erase a real recorded ID",
                     4242L, cfg.getLastRequestMsgId());
    }

    /**
     * <p>Any non-zero long is a legitimate I2NP message ID, a negative one
     * included, and has to survive the round trip.
     */
    @Test
    public void negativeIdIsPreserved() {
        PooledTunnelCreatorConfig cfg = config();
        long id = -5L;
        cfg.setLastRequestMsgId(id);
        assertEquals("any non-zero long is a legitimate ID and must survive",
                     id, cfg.getLastRequestMsgId());
    }

    /**
     * <p>The field is volatile: it is written on the build executor thread and read
     * on the expiry path, where a stale read would hide the ID entirely.
     * @throws Exception if the field is missing, which means it was renamed
     */
    @Test
    public void fieldIsVolatile() throws Exception {
        // Written on the build executor thread, read on the expiry path. A
        // non-volatile field would let a stale read hide the ID entirely.
        Field f = PooledTunnelCreatorConfig.class.getDeclaredField("_lastRequestMsgId");
        assertTrue("_lastRequestMsgId must be volatile for cross-thread visibility",
                   Modifier.isVolatile(f.getModifiers()));
    }

    /**
     * <p>The ID segment both expiry reporters print. The WARN summary and the DEBUG per-hop
     * breakdown are joined to the same send by this one value, so it is built once and both
     * call sites take it from here.
     */
    @Test
    public void theIdSegmentCarriesTheId() {
        PooledTunnelCreatorConfig cfg = configWithId(0x7FFFFFFFFFFFFFFFL);
        assertEquals("Request MsgID: " + cfg.getLastRequestMsgId(),
                     BuildExecutor.requestMsgIdSegment(cfg));
    }

    /**
     * <p>An unset ID is left out of the entry entirely, so a printed 0 can never be read as a
     * real message ID.
     */
    @Test
    public void unsetIdIsOmittedNotZero() {
        assertNull("an unset ID must be omitted entirely so a real zero is never "
                   + "mistaken for a message ID",
                   BuildExecutor.requestMsgIdSegment(config()));
    }

    /**
     * <p>The ID is labelled "Request MsgID". The token {@code replyId} is already
     * this package's duplicate-detection key, a different value, and reusing it
     * would make two IDs ambiguous in one log stream.
     */
    @Test
    public void tokenDoesNotCollideWithExistingReplyIdMeaning() {
        // BuildExecutor.replyId is this package's duplicate-detection key, set in
        // buildTunnel() and read by wasRecentlyBuilding(long). Emitting the I2NP
        // message ID under that same token would make two different IDs
        // ambiguous in one log stream.
        String out = BuildExecutor.requestMsgIdSegment(configWithId(99L));
        assertNotNull(out);
        assertFalse("must not reuse the replyId token, got: " + out,
                    out.contains("replyId="));
        assertTrue("must use the Request MsgID token, got: " + out, out.contains("Request MsgID: "));
    }

    /**
     * <p>The segment stays bounded: a 64-bit ID in decimal is at most 20 characters, and the
     * row it rides is meant to stay short.
     */
    @Test
    public void theIdSegmentIsBounded() {
        String out = BuildExecutor.requestMsgIdSegment(configWithId(Long.MAX_VALUE));
        assertNotNull(out);
        assertTrue("the ID segment grew unexpectedly: " + out,
                   out.length() <= "Request MsgID: ".length() + MAX_ID_CHARS);
    }

    /**
     * <p>A config that never belonged to a pool has no request ID to report, and the helper
     * does not probe for one it cannot have.
     */
    @Test
    public void nonPooledConfigReportsNoId() {
        assertNull("a plain config has no request ID and must not be probed blindly",
                   BuildExecutor.requestMsgIdSegment(plainConfig()));
    }

    // -- helpers ------------------------------------------------------------

    /**
     * <p>A config with a known request message ID already recorded.
     *
     * @param id the ID to record
     * @return a fresh config carrying that ID
     */
    private PooledTunnelCreatorConfig configWithId(long id) {
        PooledTunnelCreatorConfig cfg = config();
        cfg.setLastRequestMsgId(id);
        return cfg;
    }

    /**
     * <p>A build config that never belonged to a pool - the case the ID helper guards on,
     * since only a pooled config records a request ID.
     *
     * @return a fresh three-hop outbound config
     */
    private TunnelCreatorConfig plainConfig() {
        return new TCConfig(null, 3, false);
    }
}
