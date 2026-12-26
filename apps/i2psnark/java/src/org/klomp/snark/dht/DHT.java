package org.klomp.snark.dht;

/*
 *  GPLv2 or later
 */

import java.util.Collection;
import net.i2p.data.Destination;
import net.i2p.data.Hash;

/**
 * <p>Stub for KRPC.
 *
 * @since 0.8.4
 */
public interface DHT {

    /**
     * <p>The UDP query port.
     *
     * @return The UDP query port
     */
    public int getPort();

    /**
     * <p>The UDP response port.
     *
     * @return The UDP response port
     */
    public int getRPort();

    /**
     * <p>Ping. We don't have a NID yet so the node is presumed to be absent from our DHT.
     * Non-blocking, does not wait for pong. If and when the pong is received the node will be
     * inserted in our DHT.
     *
     * @param dest the destination to ping
     * @param port the UDP port to ping
     */
    public void ping(Destination dest, int port);

    /**
     * <p>Fetch peers for a torrent, and announce to the closest annMax nodes we find. Blocking!
     * Caller should run in a thread.
     *
     * @param ih the Info Hash (torrent)
     * @param max maximum number of peers to return
     * @param maxWait the maximum time to wait (ms) must be &gt; 0
     * @param annMax the number of peers to announce to
     * @param annMaxWait the maximum total time to wait for announces, may be 0 to return
     *                   immediately without waiting for acks
     * @param isSeed true if seed, false if leech
     * @param noSeeds true if we do not want seeds in the result
     * @return possibly empty (never null)
     */
    public Collection<Hash> getPeersAndAnnounce(
            byte[] ih,
            int max,
            long maxWait,
            int annMax,
            long annMaxWait,
            boolean isSeed,
            boolean noSeeds);

    /**
     * <p>Fetch peers for a torrent without announcing us to the swarm - the same lookup as
     * {@link #getPeersAndAnnounce}, minus the announce that follows it. For a torrent that
     * is only looking the metadata up and has no data to hand on. Blocking! Caller should
     * run in a thread.
     *
     * @param ih the Info Hash (torrent)
     * @param max maximum number of peers to return
     * @param maxWait the maximum time to wait (ms) must be &gt; 0
     * @param noSeeds true if we do not want seeds in the result
     * @return possibly empty (never null)
     * @since 0.9.72+
     */
    public Collection<Hash> getPeers(byte[] ih, int max, long maxWait, boolean noSeeds);

    /**
     * <p>Announce to ourselves. Non-blocking.
     *
     * @param ih the Info Hash (torrent)
     * @param isSeed true if seed, false if leech
     */
    public void announce(byte[] ih, boolean isSeed);

    /**
     * <p>Announce somebody else we know about to ourselves. Non-blocking.
     *
     * @param ih the Info Hash (torrent)
     * @param peerHash the peer's Hash
     * @param isSeed true if seed, false if leech
     */
    public void announce(byte[] ih, byte[] peerHash, boolean isSeed);

    /**
     * <p>Remove reference to ourselves in the local tracker. Use when shutting down the torrent
     * locally. Non-blocking.
     *
     * @param ih the Info Hash (torrent)
     */
    public void unannounce(byte[] ih);

    /**
     * <p>Announce to the closest DHT peers. Blocking unless maxWait &lt;= 0 Caller should run in a
     * thread. This also automatically announces ourself to our local tracker. For best results do a
     * getPeers() first so we have tokens.
     *
     * @param ih the Info Hash (torrent)
     * @param max maximum number of peers to announce to
     * @param maxWait the maximum total time to wait (ms) or 0 to do all in parallel and return
     *                immediately.
     * @param isSeed true if seed, false if leech
     * @return the number of successful announces, not counting ourselves.
     */
    public int announce(byte[] ih, int max, long maxWait, boolean isSeed);

    /** <p>Stop everything. */
    public void stop();

    /**
     * <p>Known nodes, not estimated total network size.
     *
     * @return the number of known nodes in the DHT
     */
    public int size();

    /**
     * <p>Debug info, HTML formatted.
     *
     * @return HTML string with DHT status information
     */
    public String renderStatusHTML();
}
