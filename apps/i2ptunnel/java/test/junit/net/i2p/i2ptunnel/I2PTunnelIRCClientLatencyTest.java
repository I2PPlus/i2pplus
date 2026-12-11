package net.i2p.i2ptunnel;

import java.util.Properties;

import net.i2p.client.streaming.I2PSocketOptions;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * <p>Unit tests for the IRC latency-tolerance profile applied by
 * I2PTunnelIRCClient.setLatencyTolerantOptions: the option keys it writes,
 * the window it writes, and the operator settings it must not overwrite.
 */
public class I2PTunnelIRCClientLatencyTest {

    /**
     * <p>The idle-client timeout an I2P IRC server applies, as the network
     * configures it.
     */
    private static final long SERVER_PING_TIMEOUT_MS = 300 * 1000L;

    /**
     * <p>The PING cycle an IRC client runs, deliberately set past the server's
     * timeout.
     */
    private static final long CLIENT_PING_CYCLE_MS = 320 * 1000L;

    /**
     * <p>The tunnel's own idle close, the i2ptunnel.config closeIdleTime in use.
     */
    private static final long TUNNEL_IDLE_CLOSE_MS = 15 * 60 * 1000L;

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for
     * each one; the class carries no per-test state, only the option keys the
     * profile is checked against.
     *
     * @since 0.9.72+
     */
    public I2PTunnelIRCClientLatencyTest() {}

    /**
     * <p>The tolerance is two full IRC keepalive cycles: the quiet gap a healthy
     * session carries is the client's 320s PING cycle, and the window has to
     * clear it by a cycle, not by seconds.
     */
    @Test
    public void testLatencyTolerance_IsTwoKeepaliveCycles() {
        assertEquals(600 * 1000L, I2PTunnelIRCClient.IRC_LATENCY_TOLERANCE_MS);
    }

    /**
     * <p>The bound has to sit above the IRC keepalive cycle with real margin - a
     * PONG crossing a slow path is the case it exists for - and below the
     * tunnel's own idle close, so the teardown names a reason instead of the
     * tunnel going quiet on its own.
     */
    @Test
    public void testLatencyTolerance_ClearsTheKeepaliveCycle() {
        long tol = I2PTunnelIRCClient.IRC_LATENCY_TOLERANCE_MS;
        assertTrue("a full cycle past the server's 300s timeout, got " + tol,
                   tol >= 2 * SERVER_PING_TIMEOUT_MS);
        assertTrue("more than 1.5x the client's 320s cycle, got " + tol,
                   tol * 2 > 3 * CLIENT_PING_CYCLE_MS);
        assertTrue("inside the tunnel's idle close, got " + tol,
                   tol < TUNNEL_IDLE_CLOSE_MS);
    }

    /**
     * <p>The tolerance has to outlast both router-wide streaming bounds it
     * replaces, or raising the IRC one would not change the outcome.
     */
    @Test
    public void testLatencyTolerance_OutlastsTheStreamingDefaults() {
        assertTrue(I2PTunnelIRCClient.IRC_LATENCY_TOLERANCE_MS > 300000L);
        assertTrue(I2PTunnelIRCClient.IRC_LATENCY_TOLERANCE_MS > 90000L);
    }

    /**
     * <p>The keys are written out in the tunnel rather than imported from the
     * streaming module, so a rename there has to fail here.
     */
    @Test
    public void testOptionKeys_MatchTheStreamingModule() {
        assertEquals("i2p.streaming.stallGiveupMs",
                     I2PTunnelIRCClient.PROP_STALL_GIVEUP_MS);
        assertEquals("i2p.streaming.inactivityTimeout",
                     I2PTunnelIRCClient.PROP_INACTIVITY_TIMEOUT);
        assertEquals("i2p.streaming.establishedMaxResends",
                     I2PTunnelIRCClient.PROP_ESTABLISHED_MAX_RESENDS);
    }

    /**
     * <p>The resend ceiling is four times the 600s tolerance counted in sends, so
     * it stays clear of every liveness bound instead of racing them. At the
     * measured one resend a second, one send per second of tolerance lands the
     * cap in the same 600s as the socket read timeout - and 49 sessions were
     * closed by that counter before it moved.
     */
    @Test
    public void testEstablishedResends_ClearOfTheLivenessBounds() {
        assertEquals(2400, I2PTunnelIRCClient.IRC_ESTABLISHED_MAX_RESENDS);
        assertEquals(4 * I2PTunnelIRCClient.IRC_LATENCY_TOLERANCE_MS / 1000L,
                     I2PTunnelIRCClient.IRC_ESTABLISHED_MAX_RESENDS);
        // the counter has to outlast the read timeout, or the counter is what
        // ends the session
        assertTrue(I2PTunnelIRCClient.IRC_ESTABLISHED_MAX_RESENDS >
                   I2PTunnelIRCClient.readTimeoutMs(null) / 1000L);
    }

    /**
     * <p>An IRC tunnel with nothing configured gets all three bounds raised.
     */
    @Test
    public void testAppliesAllBoundsWhenUnset() {
        Properties opts = new Properties();
        I2PTunnelIRCClient.setLatencyTolerantOptions(opts);
        String giveup = I2PTunnelIRCClient.PROP_STALL_GIVEUP_MS;
        String silence = I2PTunnelIRCClient.PROP_INACTIVITY_TIMEOUT;
        String resends = I2PTunnelIRCClient.PROP_ESTABLISHED_MAX_RESENDS;
        assertEquals("600000", opts.getProperty(giveup));
        assertEquals("600000", opts.getProperty(silence));
        assertEquals("2400", opts.getProperty(resends));
    }

    /**
     * <p>A stall give-up the operator set wins outright, and the other bound
     * is still raised.
     */
    @Test
    public void testKeepsConfiguredStallGiveup() {
        Properties opts = new Properties();
        String giveup = I2PTunnelIRCClient.PROP_STALL_GIVEUP_MS;
        String silence = I2PTunnelIRCClient.PROP_INACTIVITY_TIMEOUT;
        opts.setProperty(giveup, "60000");
        I2PTunnelIRCClient.setLatencyTolerantOptions(opts);
        assertEquals("60000", opts.getProperty(giveup));
        assertEquals("600000", opts.getProperty(silence));
    }

    /**
     * <p>An inactivity window the operator set wins outright, and the other
     * bound is still raised.
     */
    @Test
    public void testKeepsConfiguredInactivityTimeout() {
        Properties opts = new Properties();
        String giveup = I2PTunnelIRCClient.PROP_STALL_GIVEUP_MS;
        String silence = I2PTunnelIRCClient.PROP_INACTIVITY_TIMEOUT;
        opts.setProperty(silence, "240000");
        I2PTunnelIRCClient.setLatencyTolerantOptions(opts);
        assertEquals("240000", opts.getProperty(silence));
        assertEquals("600000", opts.getProperty(giveup));
    }

    /**
     * <p>A resend ceiling the operator set wins outright - it is how a tunnel is
     * told to give up on a dead path sooner, and overriding it would put the
     * IRC profile back in charge of a number they chose.
     */
    @Test
    public void testKeepsConfiguredEstablishedResends() {
        Properties opts = new Properties();
        String resends = I2PTunnelIRCClient.PROP_ESTABLISHED_MAX_RESENDS;
        String giveup = I2PTunnelIRCClient.PROP_STALL_GIVEUP_MS;
        opts.setProperty(resends, "60");
        I2PTunnelIRCClient.setLatencyTolerantOptions(opts);
        assertEquals("60", opts.getProperty(resends));
        assertEquals("600000", opts.getProperty(giveup));
    }

    /**
     * <p>A zero or negative operator value is left alone too: it is a request
     * to disarm the bound, not a missing setting.
     */
    @Test
    public void testKeepsDisablingValues() {
        Properties opts = new Properties();
        String giveup = I2PTunnelIRCClient.PROP_STALL_GIVEUP_MS;
        String silence = I2PTunnelIRCClient.PROP_INACTIVITY_TIMEOUT;
        opts.setProperty(giveup, "0");
        opts.setProperty(silence, "-1");
        I2PTunnelIRCClient.setLatencyTolerantOptions(opts);
        assertEquals("0", opts.getProperty(giveup));
        assertEquals("-1", opts.getProperty(silence));
    }

    /**
     * <p>Only the three bounds are written; the options object is otherwise
     * untouched.
     */
    @Test
    public void testLeavesUnrelatedOptionsAlone() {
        Properties opts = new Properties();
        opts.setProperty(I2PTunnelIRCClient.PROP_DCC, "true");
        I2PTunnelIRCClient.setLatencyTolerantOptions(opts);
        assertEquals("true", opts.getProperty(I2PTunnelIRCClient.PROP_DCC));
        assertEquals(4, opts.size());
    }

    // ---------- readTimeoutMs ----------

    /**
     * <p>With no read timeout configured - no options at all, or none carrying the
     * key - the socket read is bounded by the IRC tolerance, so it outlasts the
     * server's keepalive cycle instead of ending an idle session first.
     */
    @Test
    public void testReadTimeout_DefaultsToTheTolerance() {
        assertEquals(600 * 1000L, I2PTunnelIRCClient.readTimeoutMs(null));
        assertEquals(600 * 1000L,
                     I2PTunnelIRCClient.readTimeoutMs(new Properties()));
    }

    /**
     * <p>A read timeout the operator set on the tunnel wins outright: the socket
     * is given this value after being opened with the tunnel's options, so a
     * configured value that were ignored would be silently replaced.
     */
    @Test
    public void testReadTimeout_KeepsConfiguredValue() {
        Properties opts = new Properties();
        opts.setProperty(I2PSocketOptions.PROP_READ_TIMEOUT, "45000");
        assertEquals(45 * 1000L, I2PTunnelIRCClient.readTimeoutMs(opts));
    }

    /**
     * <p>A non-positive read timeout cannot be honoured - a socket read must not
     * block forever - so the tolerance bounds it too.
     */
    @Test
    public void testReadTimeout_NonPositiveFallsBack() {
        Properties opts = new Properties();
        opts.setProperty(I2PSocketOptions.PROP_READ_TIMEOUT, "0");
        assertEquals(600 * 1000L, I2PTunnelIRCClient.readTimeoutMs(opts));
        opts.setProperty(I2PSocketOptions.PROP_READ_TIMEOUT, "-1");
        assertEquals(600 * 1000L, I2PTunnelIRCClient.readTimeoutMs(opts));
    }

    /**
     * <p>An unparseable or blank value falls back rather than ending the connect.
     */
    @Test
    public void testReadTimeout_UnparseableFallsBack() {
        Properties opts = new Properties();
        opts.setProperty(I2PSocketOptions.PROP_READ_TIMEOUT, "5 minutes");
        assertEquals(600 * 1000L, I2PTunnelIRCClient.readTimeoutMs(opts));
        opts.setProperty(I2PSocketOptions.PROP_READ_TIMEOUT, "");
        assertEquals(600 * 1000L, I2PTunnelIRCClient.readTimeoutMs(opts));
    }

    /**
     * <p>Surrounding whitespace in the config file is tolerated.
     */
    @Test
    public void testReadTimeout_TrimsSurroundingSpace() {
        Properties opts = new Properties();
        opts.setProperty(I2PSocketOptions.PROP_READ_TIMEOUT, "  60000  ");
        assertEquals(60 * 1000L, I2PTunnelIRCClient.readTimeoutMs(opts));
    }
}
