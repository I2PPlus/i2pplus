package net.i2p.router.tunnel;

import net.i2p.router.RouterContext;

/**
 * <p>Since TunnelCreatorConfig is now abstract.
 * @since 0.9.42
 */
public class TCConfig extends TunnelCreatorConfig {

    /**
     * <p>A tunnel of the given direction and hop count, for
     * tests needing a concrete {@link TunnelCreatorConfig}.
     *
     * @param ctx the router context to hold
     * @param length the hop count, 1 or more
     * @param isInbound true for an inbound tunnel, false for
     *                  an outbound one
     */
    public TCConfig(RouterContext ctx, int length, boolean isInbound) {
        super(ctx, length, isInbound);
    }
}
