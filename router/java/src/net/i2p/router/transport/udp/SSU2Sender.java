package net.i2p.router.transport.udp;

import com.southernstorm.noise.protocol.CipherState;
import java.io.IOException;
import java.net.InetAddress;
import java.util.List;

/**
 * <p>Basic interface over top of PeerState2 and PeerStateDestroyed,
 * so we can pass them both to PacketBuilder2 to send packets.
 *
 * @since 0.9.57
 */
interface SSU2Sender {
    /**
     * <p>Remote host ID.
     *
     * @return the peer's IP and port as a RemoteHostId
     */
    RemoteHostId getRemoteHostId();
    /**
     * <p>Whether the remote is IPv6.
     *
     * @return true for IPv6
     */
    boolean isIPv6();
    /**
     * <p>Remote IP address.
     *
     * @return remote IP address
     */
    InetAddress getRemoteIPAddress();
    /**
     * <p>Remote port.
     *
     * @return the port in the 1-65535 range
     */
    int getRemotePort();
    /**
     * <p>Maximum transmission unit.
     *
     * @return the largest payload size to build packets to, between
     *         {@link PeerState2#MIN_MTU} and {@link PeerState2#MAX_MTU}
     */
    int getMTU();
    /**
     * <p>Next packet number to use.
     *
     * @return next packet number
     * @throws IOException if the peer is already dead and cannot send
     */
    long getNextPacketNumber() throws IOException;
    /**
     * <p>Connection ID to use when sending.
     *
     * @return send connection ID
     */
    long getSendConnID();
    /**
     * <p>Cipher to use when sending.
     *
     * @return the cipher state; the caller must sync on it while encrypting
     */
    CipherState getSendCipher();
    /**
     * <p>Header encryption key 1.
     *
     * @return send header encrypt key 1
     */
    byte[] getSendHeaderEncryptKey1();
    /**
     * <p>Header encryption key 2.
     *
     * @return send header encrypt key 2
     */
    byte[] getSendHeaderEncryptKey2();
    /**
     * <p>Reason the connection was destroyed.
     *
     * @param reason the {@link SSU2Util} termination code, echoed to the peer in
     *               a SessionDestroy and ignored once destroyed
     */
    void setDestroyReason(int reason);
    /**
     * <p>Bitfield of received messages.
     *
     * @return received messages bitfield
     */
    SSU2Bitfield getReceivedMessages();
    /**
     * <p>Bitfield of acked messages.
     *
     * @return acked messages bitfield
     */
    SSU2Bitfield getAckedMessages();
    /**
     * <p>Records that a set of fragments was sent.
     *
     * @param pktNum the packet number the fragments were sent under
     * @param length the total payload length those fragments add up to
     * @param fragments fragment list
     */
    void fragmentsSent(long pktNum, int length, List<PacketBuilder2.Fragment> fragments);
    /**
     * <p>Flags byte.
     *
     * @return flags byte
     */
    byte getFlags();
}
