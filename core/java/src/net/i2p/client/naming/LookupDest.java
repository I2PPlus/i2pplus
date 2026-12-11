/*
 * Released into the public domain
 * with no warranty of any kind, either expressed or implied.
 */
package net.i2p.client.naming;

import net.i2p.I2PAppContext;
import net.i2p.client.I2PClient;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.client.I2PSimpleClient;
import net.i2p.data.Base32;
import net.i2p.data.Destination;
import net.i2p.data.Hash;

import java.util.Properties;

/**
 * <p>Connect via I2CP and ask the router to look up
 * the lease of a hash, convert it to a Destination and return it.
 * Obviously this can take a while.
 * <p>
 * All calls are blocking and return null on failure.
 * Timeout is 15 seconds.
 * To do: Add methods that allow specifying the timeout.
 * <p>
 * As of 0.8.3, standard I2PSessions support lookups,
 * including multiple lookups in parallel, and overriding
 * the default timeout.
 * Using an existing I2PSession is much more efficient and
 * flexible than using this class.
 * <p>
 * Public since 0.9.45 only for {@link #main}. Not a public API.
 */
public class LookupDest {

    /** <p>Milliseconds a blocking lookup waits when no timeout is given (15 seconds). */
    private static final long DEFAULT_TIMEOUT = (long) 15 * 1000;

    /**
     * <p>Create a new LookupDest instance.
     *
     * @param context the application context, unused by this constructor
     */
    protected LookupDest(I2PAppContext context) {}

    /**
     * <p>Look up a destination by Base32 hash.
     *
     * @param ctx the application context
     * @param key 52 chars (do not include the .b32.i2p suffix)
     * @return the destination, or null if not found
     * @throws I2PSessionException if there is an I2CP error
     */
    static Destination lookupBase32Hash(I2PAppContext ctx, String key) throws I2PSessionException {
        byte[] h = Base32.decode(key);
        if (h == null) return null;
        return lookupHash(ctx, h);
    }

    /**
     * <p>Look up a destination by hash.
     *
     * @param ctx the application context
     * @param h 32 byte hash
     * @return the destination, or null if not found
     * @throws I2PSessionException if there is an I2CP error
     */
    private static Destination lookupHash(I2PAppContext ctx, byte[] h) throws I2PSessionException {
        Hash key = Hash.create(h);
        Destination rv = null;
        I2PClient client = new I2PSimpleClient();
        Properties opts = getOpts(ctx);
        I2PSession session = null;
        try {
            session = client.createSession(null, opts);
            session.connect();
            rv = session.lookupDest(key, DEFAULT_TIMEOUT);
        } finally {
            if (session != null) session.destroySession();
        }
        return rv;
    }

    /**
     * <p>Any hostname, but this is for long-format b32.
     *
     * @param ctx the context to read the I2CP client options from
     * @param hostname a "b33" hostname, 64+ chars ending with ".b32.i2p"
     * @return the destination, or null on failure
     * @throws I2PSessionException if the I2CP session cannot be created or connected
     * @since 0.9.40
     */
    static Destination lookupHostname(I2PAppContext ctx, String hostname) throws I2PSessionException {
        Destination rv = null;
        I2PClient client = new I2PSimpleClient();
        Properties opts = getOpts(ctx);
        I2PSession session = null;
        try {
            session = client.createSession(null, opts);
            session.connect();
            rv = session.lookupDest(hostname, DEFAULT_TIMEOUT);
        } finally {
            if (session != null) session.destroySession();
        }
        return rv;
    }

    /**
     * <p>I2CP options from the context.
     *
     * @param ctx the application context supplying the I2CP client settings
     * @return a fresh Properties holding the I2CP host, port, SSL, user, and
     *         password settings from the context, empty when the context is a
     *         router context and has no I2CP client settings to copy
     * @since 0.9.40 split out from above
     */
    private static Properties getOpts(I2PAppContext ctx) {
        Properties opts = new Properties();
        if (!ctx.isRouterContext()) {
            String s = ctx.getProperty(I2PClient.PROP_TCP_HOST);
            if (s != null) opts.put(I2PClient.PROP_TCP_HOST, s);
            s = ctx.getProperty(I2PClient.PROP_TCP_PORT);
            if (s != null) opts.put(I2PClient.PROP_TCP_PORT, s);
            s = ctx.getProperty(I2PClient.PROP_ENABLE_SSL);
            if (s != null) opts.put(I2PClient.PROP_ENABLE_SSL, s);
            s = ctx.getProperty(I2PClient.PROP_USER);
            if (s != null) opts.put(I2PClient.PROP_USER, s);
            s = ctx.getProperty(I2PClient.PROP_PW);
            if (s != null) opts.put(I2PClient.PROP_PW, s);
        }
        return opts;
    }

    /**
     * <p>Supports hostnames and extended b32.
     *
     * @param args command line arguments
     */
    public static void main(String[] args) {
        // TODO: does not support I2CP options.
        if (args.length != 1) {
            System.err.println("Usage: LookupDest hostname|b32");
            System.exit(1);
        }
        try {
            Destination dest = lookupHostname(I2PAppContext.getGlobalContext(), args[0]);
            if (dest == null) System.err.println("Destination not found!");
            else System.out.println(dest.toBase64());
        } catch (I2PSessionException ise) {
            ise.printStackTrace();
        }
    }
}
