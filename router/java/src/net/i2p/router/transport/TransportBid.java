package net.i2p.router.transport;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

/**
 * <p>Represents a transport's bid for message delivery cost.
 * Provide a bid for how much it would "cost" to transfer a message of a
 * particular peer.
 *
 */
public class TransportBid {
    /** <p>Latency the transport promises, in milliseconds. */
    private int _latencyMs;
    /** <p>The transport making this bid. */
    private Transport _transport;
    /**
     * <p>Sentinel cost a transport bids when it cannot deliver the message right now.
     */
    public static final int TRANSIENT_FAIL = 999999;
    /**
     * <p>Creates a bid with no latency cost yet, marked by a negative bid value.
     */
    public TransportBid() {_latencyMs = -1;}

    /**
     * <p>How long this transport thinks it would take to send the message
     * This is the actual bid value, lower is better, and it doesn't really have
     * anything to do with latency.
     * @return the latency ms
     */
    public int getLatencyMs() {return _latencyMs;}
    /**
     * <p>The latency bid value in milliseconds.
     * @param milliseconds the delivery cost this transport is bidding, in milliseconds; lower is better, and negative means no bid was made
     */
    public void setLatencyMs(int milliseconds) {_latencyMs = milliseconds;}

    /**
     * <p>Specifies the transport that offered this bid.
     * @return the transport making the bid, or null if not yet recorded
     */
    public Transport getTransport() {return _transport;}
    /**
     * <p>The transport that offered this bid.
     * @param transport the transport making the bid, recorded so the cost can be attributed when the message is assigned
     */
    public void setTransport(Transport transport) {_transport = transport;}
}
