package net.i2p.router.message;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import net.i2p.data.Hash;
import net.i2p.data.i2np.GarlicMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.router.RouterIdentity;
import net.i2p.router.HandlerJobBuilder;
import net.i2p.router.Job;
import net.i2p.router.RouterContext;
import net.i2p.util.RandomSource;

/**
 * <p>
 * Builds jobs to process garlic messages received outside tunnels. Handles floodfill netdb operations and garlic routing for direct peer communications.
 * <p>This is the handler for garlic message not received down a tunnel, which is the
 * case for floodfills receiving netdb messages.
 * It is not the handler for garlic messages received down a tunnel,
 * as InNetMessagePool short circuits tunnel messages,
 * and those garlic messages are handled in InboundMessageDistributor.</p>
 */
public class GarlicMessageHandler implements HandlerJobBuilder {
    /** <p>The router handling the message. */
    private final RouterContext _context;
    /** <p>Xor mask for this router's own message ids. */
    private final long _msgIDBloomXorLocal;
    /** <p>Xor mask for messages from other routers. */
    private final long _msgIDBloomXorRouter;
    /** <p>Xor mask for messages arriving through a tunnel. */
    private final long _msgIDBloomXorTunnel;
    /**
     * <p>Create a handler that draws a fresh random message-ID XOR mask for each
     * of the local, router and tunnel scopes.
     *
     * @param context the router context the built jobs run against
     */
    public GarlicMessageHandler(RouterContext context) {
        _context = context;
        _msgIDBloomXorLocal = RandomSource.getInstance().nextLong(I2NPMessage.MAX_ID_VALUE);
        _msgIDBloomXorRouter = RandomSource.getInstance().nextLong(I2NPMessage.MAX_ID_VALUE);
        _msgIDBloomXorTunnel = RandomSource.getInstance().nextLong(I2NPMessage.MAX_ID_VALUE);
    }
    /**
     * <p>Create a handler using fixed message-ID XOR masks, so the bloom filters
     * can be primed identically across restarts.
     *
     * @param context the router context the built jobs run against
     * @param msgIDBloomXorLocal mask applied to message IDs in the local scope
     * @param msgIDBloomXorRouter mask applied to message IDs in the router scope
     * @param msgIDBloomXorTunnel mask applied to message IDs in the tunnel scope
     */
    public GarlicMessageHandler(RouterContext context, long msgIDBloomXorLocal, long msgIDBloomXorRouter, long msgIDBloomXorTunnel) {
        _context = context;
        _msgIDBloomXorLocal = msgIDBloomXorLocal;
        _msgIDBloomXorRouter = msgIDBloomXorRouter;
        _msgIDBloomXorTunnel = msgIDBloomXorTunnel;
    }
    /** <p>Create and return a job to handle this message. */

    public Job createJob(I2NPMessage receivedMessage, RouterIdentity from, Hash fromHash) {
        return new HandleGarlicMessageJob(_context, (GarlicMessage)receivedMessage, from, fromHash, _msgIDBloomXorLocal, _msgIDBloomXorRouter, _msgIDBloomXorTunnel);
    }

}
