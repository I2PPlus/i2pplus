package net.i2p.i2ptunnel.streamr;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import net.i2p.I2PAppContext;
import net.i2p.data.Destination;
import net.i2p.i2ptunnel.udp.*;
import net.i2p.util.Log;

/**
 * <p>Multi-source data distributor that forwards data to multiple sink destinations.
 */
public class MultiSource implements Source, Sink {
    /** <p>Where the incoming data is sent. */
    private Sink sink;
    /** <p>The listeners this source feeds. */
    private final List<MSink> sinks;
    /** <p>Logger for this class. */
    private final Log log = I2PAppContext.getGlobalContext().logManager().getLog(getClass());

    /**
     * <p>Creates a new multi-source distributor.
     * @since 0.9.53
     */
    public MultiSource() {
        this.sinks = new CopyOnWriteArrayList<>();
    }

    /**
     * <p>Sets the destination sink for all outgoing data.
     * @param sink the sink to receive distributed data
     * @since 0.9.53
     */
    @Override
    public void setSink(Sink sink) {
        this.sink = sink;
    }

    /**
     * <p>Initializes the multi-source. No-op for this implementation.
     * @since 0.9.53
     */
    @Override
    public void start() { /* no-op */ }

    /**
     * <p>Stops the multi-source and clears all registered sinks.
     * @since 0.9.53
     */
    public void stop() {
        this.sinks.clear();
    }

    /**
     * <p>May throw RuntimeException from underlying sinks.
     * @throws RuntimeException if one of the registered sinks fails to send the data
     * @since 0.9.53 added fromPort and toPort parameters
     */
    public void send(Destination ignoredFrom, int ignoredFromPort, int ignoredToPort, byte[] data) {
        if (sinks.isEmpty()) {
            if (log.shouldDebug())
                log.debug("No subscribers to send " + data.length + " bytes to");
            return;
        }
        if (log.shouldDebug())
            log.debug("Sending " + data.length + " bytes to " + sinks.size() + " subscribers");

        for(MSink ms : this.sinks) {
            this.sink.send(ms.dest, ms.fromPort, ms.toPort, data);
        }
    }

    /**
     * <p>Range that receive each copy of the data.
     *
     * @param ms the subscriber to deliver to, naming the destination and the port
     * @since 0.9.53 changed to MSink parameter
     */
    public void add(MSink ms) {
        sinks.add(ms);
    }

    /**
     * <p>Object identity.
     *
     * @param ms the subscriber to drop; matched against the registered sinks by
     * @since 0.9.53 changed to MSink parameter
     */
    public void remove(MSink ms) {
        sinks.remove(ms);
    }

    /**
     * <p>Sink wrapper for multi-source destinations.
     * @since 0.9.53
     */
    static class MSink {
        /** <p>Destination the message is forwarded to. */
        public final Destination dest;
        /** <p>Local port the stream arrived on. */
        public final int fromPort;
        /** <p>Local port the stream should be forwarded from. */
        public final int toPort;

        /**
         * <p>Create a forwarding entry for one destination.
         *
         * @param dest the destination to forward to
         * @param fromPort the local port the stream arrived on
         * @param toPort the local port to forward it from
         */
        public MSink(Destination dest, int fromPort, int toPort) {
            this.dest = dest; this.fromPort = fromPort; this.toPort = toPort;
        }

        /**
         * <p>Hash by source address and port.
         *
         * @return whether h code is present
         */
        @Override
        public int hashCode() {
            return dest.hashCode() | fromPort | (toPort << 16);
        }

        /**
         * <p>Two sinks are equal when their destination and both ports match.
         */
        @Override
        public boolean equals(Object o) {
            if (!(o instanceof MSink))
                return false;
            MSink s = (MSink) o;
            return dest.equals(s.dest) && fromPort == s.fromPort && toPort == s.toPort;
        }

        /**
         * <p>Returns the source port, destination and destination port as text.
         */
        @Override
        public String toString() {
            return "from port " + fromPort + " to " + dest.toBase32() + ':' + toPort;

        }
    }
}
