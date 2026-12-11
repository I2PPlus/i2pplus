package net.i2p.i2ptunnel.socks;

import java.util.Map;
import net.i2p.I2PAppContext;
import net.i2p.data.Destination;
import net.i2p.i2ptunnel.udp.*;
import net.i2p.util.Log;

/**
 * <p>Sends to one of many Sinks based on toPort.
 *
 * @param <S> type of Sink objects managed by this MultiSink
 */
public class MultiSink<S extends Sink> implements Source, Sink {
    /** <p>Open streams keyed by their SOCKS stream number. */
    private final Map<Integer, S> cache;

    /**
     * <p>Wrap the port-to-sink map that the caller keeps up to date, so that each
     * send can be dispatched to the sink registered for its destination port.
     *
     * @param cache map of toPort to Sink
     */
    public MultiSink(Map<Integer, S> cache) {
        this.cache = cache;
    }

    /** <p>Don't use this - put sinks in the cache. */
    public void setSink(Sink sink) { /* no-op */ }

    @Override
    public void start() { /* no-op */ }

    /**
     * <p>Send to a single sink looked up by toPort
     * <p>
     * May throw RuntimeException from underlying sinks.
     *
     * @param from sending destination, passed along to the sink, may be null
     * @param fromPort source port, passed along to the sink
     * @param toPort port selecting which sink receives the data
     * @throws RuntimeException if the sink selected by toPort fails to send the data
     * @since 0.9.53 added fromPort and toPort parameters
     */
    public void send(Destination from, int fromPort, int toPort, byte[] data) {
        Sink s = cache.get(toPort);
        if (s == null && toPort == 0 && cache.size() == 1) {
            // for now, do the server a favor if the toPort isn't specified
            for (Sink ss : cache.values()) {
                s = ss;
                break;
            }
        }
        if (s == null) {
            Log log = I2PAppContext.getGlobalContext().logManager().getLog(MultiSink.class);
            String frm = (from != null) ? from.toBase32() : "raw";
            if (log.shouldWarn())
                log.warn("No where to go for " + frm + " port " + fromPort + " to port " + toPort);
            return;
        }
        s.send(from, fromPort, toPort, data);
    }
}
