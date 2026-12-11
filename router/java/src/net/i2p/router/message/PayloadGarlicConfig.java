package net.i2p.router.message;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.data.Certificate;
import net.i2p.data.i2np.DeliveryInstructions;
import net.i2p.data.i2np.I2NPMessage;

/**
 * <p>A GarlicConfig that holds a single I2NPMessage payload with no sub-cloves.
 * <p>
 * This is the leaf node in the garlic clove tree. Every clove in an outbound
 * GarlicMessage is a PayloadGarlicConfig wrapping one I2NPMessage (DataMessage,
 * DeliveryStatusMessage, DatabaseStoreMessage, etc.) along with its delivery
 * instructions.
 * <p>
 * Also used directly by netdb MessageWrapper and tunnel TestJob for single-clove
 * garlic wrapping.
 */
public class PayloadGarlicConfig extends GarlicConfig {
    /** <p>The message carried inside the clove. */
    private final I2NPMessage _payload;

    /**
     * <p>Create a garlic config wrapping the given I2NP message payload.
     *
     * @param cert signing certificate identifying the destination this block is for
     * @param id the message ID
     * @param expiration the expiration time
     * @param di the delivery instructions
     * @param message the I2NP message payload
     */
    public PayloadGarlicConfig(Certificate cert, long id, long expiration,
                               DeliveryInstructions di, I2NPMessage message) {
        super(null, cert, id, expiration, di);
        _payload = message;
    }

    /**
     * <p>Specify the I2NP message to be sent - if this is set, no other cloves can be included
     * in this block.
     *
     * @return the I2NP message payload
     */
    public I2NPMessage getPayload() { return _payload; }

    @Override
    protected String getSubData() {
        return "<payloadMessage>" + _payload + "</payloadMessage>";
    }

    /**
     * <p>Not supported for single-clove configs.
     *
     * @throws UnsupportedOperationException always, as a single-clove block holds no nested cloves
     * @since 0.9.12
     */
    @Override
    public void addClove(GarlicConfig config) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Return zero, as this is a single-clove config.
     *
     * @return 0, as a single-clove block never nests
     * @since 0.9.12
     */
    @Override
    public int getCloveCount() { return 0; }

    /**
     * <p>Not supported for single-clove configs.
     *
     * @return never returns, as a single-clove block holds no nested cloves
     * @throws UnsupportedOperationException always, as a single-clove block holds no nested cloves
     * @since 0.9.12
     */
    @Override
    public GarlicConfig getClove(int index) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>No-op for single-clove configs.
     *
     * @since 0.9.12
     */
    @Override
    public void clearCloves() { /* Intentionally empty - single-clove config */ }
}
