package net.i2p.client.streaming.impl;

import net.i2p.stat.StatManager;

/**
 * <p>Every statistic the streaming module registers, in one call.
 * <p>The streaming classes still register their own stats when they are built, as
 * they always have - {@code StatManager} keeps the first definition of a name, so
 * calling this first changes nothing for them. The single entry point exists for
 * the router, which calls it during startup: a consumer that enumerates the stat
 * manager once, rather than per read, sees only the families that exist by then.
 * The Prometheus exporter does exactly that, at its own startup, and it starts
 * before the first stream is opened - so on 2026-12-17 its dump carried 1,260
 * metric families and not one of the 68 {@code stream.*} names, while the single
 * streaming stat the router registers itself, {@code streaming.duplicateCloseSent},
 * was there.
 * <p>Every registration lives in the class that reports it; this method only names
 * the four that hold them. A new streaming class that registers stats has to be
 * added here, or the router will not register its family early.
 *
 * @since 0.9.72+
 */
public class StreamStats {

    /** <p>Holder for one static call; nothing to construct. */
    private StreamStats() {}

    /**
     * <p>Register the whole streaming family.
     *
     * @param sm stat manager to register with, non-null
     * @since 0.9.72+
     */
    public static void register(StatManager sm) {
        ConnectionManager.registerStats(sm);
        ConnectionPacketHandler.registerStats(sm);
        PacketDispatcher.registerStats(sm);
        MessageHandler.registerStats(sm);
    }
}
