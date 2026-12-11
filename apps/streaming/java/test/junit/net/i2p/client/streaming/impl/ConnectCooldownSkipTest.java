package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import java.util.Properties;

import net.i2p.client.streaming.I2PSocketOptions;
import org.junit.Test;

/**
 * <p>Tests that the connect-cooldown exemption survives every hop a socket option
 * takes on its way to a connect.
 *
 * <p>The exemption is set once, by the tunnel-failover walk in i2ptunnel, and
 * then read deep inside {@link ConnectionManager}. Between those two points the
 * options object is copied by the socket manager, wrapped in
 * {@link ConnectionOptions}, copied again by {@code updateAll()} and rebuilt
 * from properties. A flag that is dropped on any of those hops is silently
 * ignored: the walk's later legs are refused exactly as before, and nothing
 * reports it. Measured on a live router on 2026-12-06, 138 walks stopped at leg
 * 1 of 4 and only 15 reached leg 2.
 *
 * @since 0.9.72+
 */
public class ConnectCooldownSkipTest {

    /**
     * <p>The hops a set flag must survive. Each case sets the flag one way and
     * reads it back after a different copy, so a hop that forgets it fails here.
     */
    public ConnectCooldownSkipTest() {
    }

    /**
     * <p>Nothing is exempt unless it is asked for: the default is that the cooldown
     * applies, so an unset property cannot quietly disable the gate.
     */
    @Test
    public void testDefaultIsNotExempt() {
        assertFalse(new I2PSocketOptionsImpl(new Properties()).getSkipConnectCooldown());
        assertFalse(new ConnectionOptions(new Properties()).getSkipConnectCooldown());
    }

    /**
     * <p>The property name in the public interface is the one the implementation
     * reads, and only "true" enables it.
     */
    @Test
    public void testPropertySetsTheFlag() {
        assertTrue(new I2PSocketOptionsImpl(props(true)).getSkipConnectCooldown());
        assertTrue(new ConnectionOptions(props(true)).getSkipConnectCooldown());
        assertFalse(new ConnectionOptions(props(false)).getSkipConnectCooldown());
        Properties junk = new Properties();
        junk.setProperty(I2PSocketOptions.PROP_SKIP_CONNECT_COOLDOWN, "yes");
        assertFalse(new ConnectionOptions(junk).getSkipConnectCooldown());
    }

    /**
     * <p>The socket manager builds each connect's options by copying the caller's
     * {@link I2PSocketOptions}; the flag has to ride along.
     */
    @Test
    public void testCopyFromSocketOptionsKeepsTheFlag() {
        I2PSocketOptionsImpl src = new I2PSocketOptionsImpl(props(true));
        assertTrue(new I2PSocketOptionsImpl(src).getSkipConnectCooldown());
        assertTrue(new ConnectionOptions(src).getSkipConnectCooldown());
        src.setSkipConnectCooldown(false);
        assertFalse(new ConnectionOptions(src).getSkipConnectCooldown());
    }

    /**
     * <p>A pooled manager re-uses one options object per destination by copying
     * another with {@code updateAll()}; the flag is a per-connect setting and
     * must be copied with the rest of them.
     */
    @Test
    public void testUpdateAllKeepsTheFlag() {
        ConnectionOptions src = new ConnectionOptions(props(true));
        ConnectionOptions dst = new ConnectionOptions(new Properties());
        dst.updateAll(src);
        assertTrue(dst.getSkipConnectCooldown());
        src.setSkipConnectCooldown(false);
        dst.updateAll(src);
        assertFalse(dst.getSkipConnectCooldown());
    }

    /**
     * <p>{@code setProperties()} applies only what the caller named: a partial
     * property set must not clear an exemption already in force.
     */
    @Test
    public void testSetPropertiesOnlyAppliesWhatIsPresent() {
        ConnectionOptions opts = new ConnectionOptions(props(true));
        opts.setProperties(new Properties());
        assertTrue(opts.getSkipConnectCooldown());
        opts.setProperties(props(false));
        assertFalse(opts.getSkipConnectCooldown());
    }

    /**
     * @param skip the value to name in the exemption property
     * @return properties naming only the cooldown exemption
     */
    private static Properties props(boolean skip) {
        Properties p = new Properties();
        p.setProperty(I2PSocketOptions.PROP_SKIP_CONNECT_COOLDOWN, String.valueOf(skip));
        return p;
    }
}
