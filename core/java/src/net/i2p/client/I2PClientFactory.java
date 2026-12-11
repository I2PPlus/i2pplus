package net.i2p.client;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.I2PAppContext;
import net.i2p.client.impl.I2PClientImpl;

/**
 * <p>Provide a means of hooking into an appropriate I2PClient implementation.
 *
 */
public class I2PClientFactory {
    /**
     * <p>Constructor. Clients are always built by the static {@link #createClient()} for a
     * given context, so an instance carries no state.
     */
    public I2PClientFactory() {}

    /**
     * <p>Create a new instance of the appropriate I2PClient with a specific context.
     *
     * @param context the I2PAppContext to use
     * @return a new {@link I2PClientImpl} bound to that context
     */
    public static I2PClient createClient(I2PAppContext context) {
        if (context == null) {
            context = I2PAppContext.getGlobalContext();
        }
        return new I2PClientImpl(context);
    }

    /**
     * <p>Create a new instance of the appropriate I2PClient.
     *
     * @return a new {@link I2PClientImpl} bound to the global context
     */
    public static I2PClient createClient() {
        return new I2PClientImpl();
    }
}
