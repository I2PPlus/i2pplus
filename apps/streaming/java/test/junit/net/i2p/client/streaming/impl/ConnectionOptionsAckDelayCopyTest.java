package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>The ack delay survives an options copy.
 *
 * <p>A socket manager keeps one set of default options and copies a new set over it
 * when its configuration is saved, and every connection takes the same copy path
 * from the manager's defaults. A field the copy leaves out is not reset to the
 * default - it keeps whatever the target already held - so a missing line reads as
 * "my setting worked" at save time and does nothing to any later connection.
 *
 * @since 0.9.72+
 */
public class ConnectionOptionsAckDelayCopyTest {

    /** <p>Runs the copy cases; it holds no state. */
    public ConnectionOptionsAckDelayCopyTest() {}

    /**
     * <p>A tuned ack delay reaches the running defaults, which is what
     * {@link I2PSocketManagerFull#setDefaultOptions} does when the configuration is
     * saved.
     */
    @Test
    public void theCopyOverRunningDefaultsCarriesTheAckDelay() {
        ConnectionOptions next = new ConnectionOptions();
        next.setSendAckDelay(100);
        ConnectionOptions running = new ConnectionOptions();
        running.updateAll(next);
        assertEquals("the saved ack delay did not reach the running defaults",
                     100, running.getSendAckDelay());
    }

    /**
     * <p>The copy constructor carries it too - every connection built from a
     * manager's options takes that path, so a miss there costs each new stream its
     * configured delay.
     */
    @Test
    public void theCopyConstructorCarriesTheAckDelay() {
        ConnectionOptions next = new ConnectionOptions();
        next.setSendAckDelay(250);
        assertEquals("the copy constructor dropped the ack delay",
                     250, new ConnectionOptions(next).getSendAckDelay());
    }

    /**
     * <p>The copy goes through the setter, so an out-of-range value is copied as the
     * clamped one: the delay is bounded to 500 ms at the top and 10 ms at the bottom.
     */
    @Test
    public void theCopyKeepsTheClamp() {
        ConnectionOptions next = new ConnectionOptions();
        next.setSendAckDelay(1);
        ConnectionOptions running = new ConnectionOptions();
        running.updateAll(next);
        assertEquals("the copy did not go through the clamped setter",
                     10, running.getSendAckDelay());
    }
}
