package net.i2p.router.transport.udp;

import static net.i2p.router.transport.udp.SSU2Util.*;

import com.southernstorm.noise.protocol.ChaChaPolyCipherState;
import com.southernstorm.noise.protocol.CipherState;
import com.southernstorm.noise.protocol.HandshakeState;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.SocketAddress;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.SessionKey;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.OutNetMessage;
import net.i2p.router.RouterContext;
import net.i2p.router.transport.udp.SSU2Payload.Block;
import net.i2p.router.transport.udp.SSU2Payload.FirstFragBlock;
import net.i2p.router.transport.udp.SSU2Payload.FollowFragBlock;
import net.i2p.router.transport.udp.SSU2Payload.I2NPBlock;
import net.i2p.util.Log;
import net.i2p.util.RandomSource;

/**
 * <p>Builds and encrypts SSU2 protocol packets for UDP transport.
 * Handles all SSU2 message types including data packets, session establishment,
 * peer testing, relay requests, and hole punching. Provides packet fragmentation,
 * padding, and encryption for secure UDP communication.
 *
 * @since 0.9.54
 */
class PacketBuilder2 {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for the packet builder. */
    private final Log _log;
    /** <p>The transport the packets go out on. */
    private final UDPTransport _transport;

    /**
     * <p>Per-thread pool of payload block objects and the reusable block list.
     * Blocks are used only within {@link #buildPacket(List, List, SSU2Sender)}
     * for serialization and are never retained after the packet is built, so
     * each thread can clear and refill its own pool across calls without
     * synchronization. Package-private for testing.
     *
     * @since 0.9.71+
     */
    static final class BlockPool {
        /** <p>A pool with nothing pooled yet; the lists grow through {@link #release(List)}.</p> */
        BlockPool() {}
        /** <p>The list passed to writePayload(); cleared and refilled per call. */
        final List<Block> blocks = new ArrayList<>(8);
        /** <p>Pooled I2NP blocks ready for reuse. */
        final List<I2NPBlock> i2npBlocks = new ArrayList<>(4);
        /** <p>Pooled first fragment blocks ready for reuse. */
        final List<FirstFragBlock> firstFragBlocks = new ArrayList<>(4);
        /** <p>Pooled follow-on fragment blocks ready for reuse. */
        final List<FollowFragBlock> followFragBlocks = new ArrayList<>(4);

        /**
         * <p>Takes an I2NP block from the pool.
         *
         * @param state the message state to fill in
         * @return a pooled block ready to fill in
         */
        I2NPBlock acquireI2NP(OutboundMessageState state) {
            if (i2npBlocks.isEmpty())
                return new I2NPBlock(state);
            I2NPBlock b = i2npBlocks.remove(i2npBlocks.size() - 1);
            b.setMessage(state);
            return b;
        }

        /**
         * <p>Takes a first fragment block from the pool.
         *
         * @param state the message state to fill in
         * @return a pooled block ready to fill in
         */
        FirstFragBlock acquireFirstFrag(OutboundMessageState state) {
            if (firstFragBlocks.isEmpty())
                return new FirstFragBlock(state);
            FirstFragBlock b = firstFragBlocks.remove(firstFragBlocks.size() - 1);
            b.setMessage(state);
            return b;
        }

        /**
         * <p>Takes a follow-on fragment block from the pool.
         *
         * @param state the message state to fill in
         * @param fragment the fragment number to carry
         * @return a pooled block ready to fill in
         */
        FollowFragBlock acquireFollowFrag(OutboundMessageState state, int fragment) {
            if (followFragBlocks.isEmpty())
                return new FollowFragBlock(state, fragment);
            FollowFragBlock b = followFragBlocks.remove(followFragBlocks.size() - 1);
            b.setMessage(state, fragment);
            return b;
        }

        /**
         * <p>Returns all the blocks to their type pools for reuse.
         * <p>The message state is cleared on the way in. A pooled block that kept
         * its state would keep that {@link OutboundMessageState}, and with it the
         * message and every fragment buffer it holds, reachable for the life of
         * the thread the pool belongs to; the pool itself holds only the block,
         * which is a few fields once the state is gone. Every acquire re-arms the
         * state before the block is handed out, so a cleared block is never read.
         *
         * @param used the blocks to return
         */
        void release(List<Block> used) {
            for (Block b : used) {
                if (b instanceof I2NPBlock) {
                    I2NPBlock ib = (I2NPBlock) b;
                    ib.clearMessage();
                    i2npBlocks.add(ib);
                } else if (b instanceof FirstFragBlock) {
                    FirstFragBlock fb = (FirstFragBlock) b;
                    fb.clearMessage();
                    firstFragBlocks.add(fb);
                } else if (b instanceof FollowFragBlock) {
                    FollowFragBlock fb = (FollowFragBlock) b;
                    fb.clearMessage();
                    followFragBlocks.add(fb);
                }
            }
        }
    }

    /** <p>The block pool, one per thread. */
    private static final ThreadLocal<BlockPool> _blockPool = new ThreadLocal<BlockPool>() {
        @Override
        protected BlockPool initialValue() {
            return new BlockPool();
        }
    };

    /**
     * <p>For debugging and stats only - does not go out on the wire.
     * These are chosen to be higher than the highest I2NP message type,
     * as a data packet is set to the underlying I2NP message type.
     * SSU2 packet type constant for debugging/stats.
     */
    static final int TYPE_FIRST = 62;
    /** <p>SSU2 packet type constant for debugging/stats. */
    static final int TYPE_ACK = TYPE_FIRST;
    /** <p>SSU2 packet type constant for debugging/stats. */
    static final int TYPE_PUNCH = 63;
    /** <p>SSU2 packet type constant for debugging/stats. */
    static final int TYPE_RESP = 64;
    /** <p>SSU2 packet type constant for debugging/stats. */
    static final int TYPE_INTRO = 65;
    /** <p>SSU2 packet type constant for debugging/stats. */
    static final int TYPE_RREQ = 66;
    /** <p>SSU2 packet type constant for debugging/stats. */
    static final int TYPE_TCB = 67;
    /** <p>SSU2 packet type constant for debugging/stats. */
    static final int TYPE_TBC = 68;
    /** <p>SSU2 packet type constant for debugging/stats. */
    static final int TYPE_TTA = 69;
    /** <p>SSU2 packet type constant for debugging/stats. */
    static final int TYPE_TFA = 70;
    /** <p>SSU2 packet type constant for debugging/stats. */
    static final int TYPE_CONF = 71;
    /** <p>SSU2 packet type constant for debugging/stats. */
    static final int TYPE_SREQ = 72;
    /** <p>SSU2 packet type constant for debugging/stats. */
    static final int TYPE_CREAT = 73;
    /** <p>SSU2 packet type constant for debugging/stats. */
    static final int TYPE_DESTROY = 74;

    /** <p>IPv4 only. */
    public static final int IP_HEADER_SIZE = 20;
    /** <p>Same for IPv4 and IPv6. */
    public static final int UDP_HEADER_SIZE = 8;

    /** <p>Padding added to a ping, to keep the packet over the 40 byte minimum. */
    private static final int PING_MIN_PACKET_BUMP = 5;

    /** <p>Minimum IPv4 data packet overhead with MAC in bytes (60). */
    public static final int MIN_DATA_PACKET_OVERHEAD = IP_HEADER_SIZE + UDP_HEADER_SIZE + DATA_HEADER_SIZE + MAC_LEN;

    /** <p>IPv6 header size in bytes. */
    public static final int IPV6_HEADER_SIZE = 40;
    /** <p>Minimum IPv6 data packet overhead with MAC in bytes (80). */
    public static final int MIN_IPV6_DATA_PACKET_OVERHEAD = IPV6_HEADER_SIZE + UDP_HEADER_SIZE + DATA_HEADER_SIZE + MAC_LEN;

    /** <p>Most ack ranges allowed in one packet. */
    private static final int ABSOLUTE_MAX_ACK_RANGES = 512;

    /**
     * <p>Most fragments one RouterInfo block may be split across. The total is the
     * low nibble of the fragment field in the header, so a 16th fragment would be
     * written as 0 and never reassembled.
     */
    static final int MAX_RIBLOCK_FRAGMENTS = 15;

    /**
     * <p>Higher than all other OutNetMessage priorities, but still droppable,
     * and will be shown in the {@code codel.UDP-Sender.drop.500} stat.
     */
    static final int PRIORITY_HIGH = 550;
    /** <p>Send priority of the medium class messages. */
    private static final int PRIORITY_MEDIUM = OutNetMessage.PRIORITY_MEDIUM;

    /** <p>Packets between date and time blocks. */
    private static final int DATETIME_SEND_FREQUENCY = 256;

    /**
     * <p>Class for passing multiple fragments to buildPacket().
     *
     * @since 0.9.16, moved from the removed SSU1 PacketBuilder
     */
    public static class Fragment {
        /**
         * <p>The outbound message state.
         */
        public final OutboundMessageState state;
        /**
         * <p>The fragment number.
         */
        public final int num;

        /**
         * <p>One fragment's slice of an outbound message, identified by its index.
         *
         * @param state the outbound message state
         * @param num fragment number within the message, {@code 0} for the first
         */
        public Fragment(OutboundMessageState state, int num) {
            this.state = state;
            this.num = num;
        }

        /**
         * <p>String representation of this fragment.
         */
        @Override
        public String toString() {
            return "Fragment " + num + " (" + state.fragmentSize(num) + " bytes)" + state;
        }
    }

    /**
     * <p>No state, all methods are thread-safe.
     *
     * @param ctx router context for logging, randomness, and router identity
     * @param transport may be null for unit testing only
     */
    public PacketBuilder2(RouterContext ctx, UDPTransport transport) {
        _context = ctx;
        _transport = transport;
        _log = ctx.logManager().getLog(PacketBuilder2.class);
        // all createRateStat in UDPTransport
    }

    /**
     * <p>Will a packet to 'peer' that already has 'numFragments' fragments
     * totalling 'curDataSize' bytes fit another fragment?
     * This includes the 3 byte block overhead, but NOT the 5 byte followon fragment overhead.
     * <p>
     * This doesn't leave anything for acks or anything else.
     *
     * @param peer supplies the MTU and address family for the overhead
     * @param numFragments &gt;= 1
     * @param curDataSize bytes of body already committed by those fragments
     * @return max additional fragment size
     */
    public static int getMaxAdditionalFragmentSize(PeerState peer, int numFragments, int curDataSize) {
        int available = peer.getMTU() - curDataSize;
        if (peer.isIPv6())
            available -= MIN_IPV6_DATA_PACKET_OVERHEAD;
        else
            available -= MIN_DATA_PACKET_OVERHEAD;
        // OVERHEAD above includes 1 * FRAGMENT_HEADER_SIZE;
        // this adds for the others, plus the new one.
        available -= numFragments * FIRST_FRAGMENT_HEADER_SIZE;
        return available;
    }

    /**
     * <p>Total bytes a single fragment contributes to a data packet body:
     * the fragment payload plus the per-block header, plus the extra
     * 5-byte overhead carried by follow-on fragments (fragment number and
     * message ID).
     *
     * @param fragmentSize size of the fragment payload from
     *                     {@link OutboundMessageState#fragmentSize(int)}
     * @param fragment {@code 0} for the first fragment, &gt; 0 for follow-ons
     * @return total body bytes for this fragment
     * @since 0.9.71+
     */
    static int fragmentDataSize(int fragmentSize, int fragment) {
        return fragmentSize + SSU2Payload.BLOCK_HEADER_SIZE + (fragment > 0 ? 5 : 0);
    }

    /**
     * <p>Size of the IP + UDP headers for a data packet to a peer.
     * This excludes the SSU2 short packet header and MAC.
     *
     * @param isIPv6 {@code true} for IPv6 peers
     * @return combined IP and UDP header size in bytes
     * @since 0.9.71+
     */
    static int dataPacketHeaderSize(boolean isIPv6) {
        if (isIPv6)
            return IPV6_HEADER_SIZE + UDP_HEADER_SIZE;
        return IP_HEADER_SIZE + UDP_HEADER_SIZE;
    }

    /**
     * <p>Minimum fixed overhead (IP + UDP + short packet header + MAC) of a
     * data packet, used to compute how much room remains for acks and body
     * blocks at the peer's MTU.
     *
     * @param isIPv6 {@code true} for IPv6 peers
     * @return {@link #MIN_IPV6_DATA_PACKET_OVERHEAD} or {@link #MIN_DATA_PACKET_OVERHEAD}
     * @since 0.9.71+
     */
    static int dataPacketOverhead(boolean isIPv6) {
        if (isIPv6)
            return MIN_IPV6_DATA_PACKET_OVERHEAD;
        return MIN_DATA_PACKET_OVERHEAD;
    }

    /**
     * <p>Sum of the on-wire lengths of the non-fragment blocks to be appended
     * to a data packet, used to budget ack space.
     *
     * @param otherBlocks may be {@code null} or empty
     * @return total block lengths, {@code 0} when null/empty
     * @since 0.9.71+
     */
    static int otherBlocksSize(List<Block> otherBlocks) {
        if (otherBlocks == null)
            return 0;
        int rv = 0;
        for (Block block : otherBlocks) {
            rv += block.getTotalLength();
        }
        return rv;
    }

    /**
     * <p>Whether enough ack space remains to fit at least one ack range.
     * An ack block needs its own block header plus a 5-byte first range.
     *
     * @param availableForAcks bytes free after the payload fragments
     * @return {@code true} when an ack block can be emitted
     * @since 0.9.71+
     */
    static boolean hasRoomForAckBlock(int availableForAcks) {
        return availableForAcks >= SSU2Payload.BLOCK_HEADER_SIZE + 5;
    }

    /**
     * <p>Maximum number of ack ranges that fit in the free space, capped at
     * {@link #ABSOLUTE_MAX_ACK_RANGES}. Each additional range costs 2 bytes.
     *
     * @param availableForAcks bytes free after the payload fragments
     * @return range count, &gt;= 0
     * @since 0.9.71+
     */
    static int maxAckRanges(int availableForAcks) {
        return Math.min((availableForAcks - (SSU2Payload.BLOCK_HEADER_SIZE + 5)) / 2, ABSOLUTE_MAX_ACK_RANGES);
    }

    /**
     * <p>Whether a message is carried as a single I2NP block: the first
     * fragment is also the only fragment.
     *
     * @param fragment fragment number within the message ({@code 0} = first)
     * @param count total fragments in the message
     * @return {@code true} for a one-fragment message
     * @since 0.9.71+
     */
    static boolean isSingleFragment(int fragment, int count) {
        return fragment == 0 && count == 1;
    }

    /**
     * <p>Whether this packet number falls on the boundary where a DateTime
     * block should be emitted ({@code packetNumber % DATETIME_SEND_FREQUENCY
     * == DATETIME_SEND_FREQUENCY - 1}). Kept cheap via a power-of-two mask.
     *
     * @param packetNumber the packet's sequence number
     * @return {@code true} to send a DateTime block
     * @since 0.9.71+
     */
    static boolean isDateTimeSendPeriod(long packetNumber) {
        return (packetNumber & (DATETIME_SEND_FREQUENCY - 1)) == DATETIME_SEND_FREQUENCY - 1;
    }

    /**
     * <p>Whether a 7-byte DateTime block still fits in the packet at the
     * peer's MTU, counting the short header and MAC that surround the body.
     *
     * @param ipHeaderSize IP + UDP header size for this peer
     * @param sizeWritten bytes written to the body so far
     * @param mtu the peer's current MTU
     * @return {@code true} when the block fits
     * @since 0.9.71+
     */
    static boolean fitsDateTimeBlock(int ipHeaderSize, int sizeWritten, int mtu) {
        return ipHeaderSize + SHORT_HEADER_SIZE + sizeWritten + 7 + MAC_LEN <= mtu;
    }

    /**
     * <p>This builds a data packet (PAYLOAD_TYPE_DATA).
     * See the methods below for the other message types.
     * <p>
     * Note that while the UDP message spec allows for more than one fragment in a message,
     * this method writes exactly one fragment.
     * For no fragments use buildAck().
     *
     * @param state the outbound message state
     * @param fragment fragment number within the message, {@code 0} for the first
     * @param peer the destination session
     * @return ready to send packet, non-null
     * @throws IOException if peer is dead
     */
    public UDPPacket buildPacket(OutboundMessageState state, int fragment, PeerState2 peer) throws IOException {
        List<Fragment> frags = Collections.singletonList(new Fragment(state, fragment));
        return buildPacket(frags, peer);
    }

    /**
     * <p>Build a packet from multiple fragments.
     *
     * @param fragments one or more fragments of a message, in fragment order
     * @param peer the destination session
     * @return ready to send packet, non-null
     * @throws IOException if peer is dead
     */
    public UDPPacket buildPacket(List<Fragment> fragments, PeerState2 peer) throws IOException {
        return buildPacket(fragments, null, peer);
    }

    /**
     * <p>The priority to stamp an SSU2 data packet with, from the highest priority
     * of the messages it carries.
     * <p>There is deliberately no floor. The class was written with
     * {@link OutNetMessage#PRIORITY_PARTICIPATING} (200) as the priority of
     * traffic we relay for others, and the send queue drops and orders by that
     * class - {@code CoDelPriorityBlockingQueue} keeps buckets at 100, 200, 300,
     * 400 and 500, and NTCP's {@code PrioritySendPool} dequeues our own data
     * ahead of transit. Seeding the packet at {@link OutNetMessage#PRIORITY_MEDIUM}
     * (400) and only ever raising it made the 200 class unreachable here, so
     * every transit packet went out at the same priority as our own router
     * traffic and the class the constants were written for did not exist on
     * SSU2.
     * <p>A packet carrying no fragments carries nothing to rank: an ack-only
     * packet keeps the medium priority {@link #buildACK(PeerState2)} gives one.
     *
     * @param highestFragmentPriority the highest priority among the fragments
     *                                being sent, 0 if there are none
     * @return the priority to stamp, never below
     *         {@link OutNetMessage#PRIORITY_LOWEST}
     * @since 0.9.72+
     */
    static int dataPacketPriority(int highestFragmentPriority) {
        return highestFragmentPriority > 0 ? highestFragmentPriority : PRIORITY_MEDIUM;
    }

    /**
     * <p>Build a packet from multiple fragments and optional other blocks.
     *
     * @param fragments one or more fragments of a message, in fragment order;
     *                  empty for an ack-only packet
     * @param otherBlocks may be null or empty
     * @param peer the destination session
     * @return ready to send packet, non-null
     * @throws IOException if peer is dead
     */
    public UDPPacket buildPacket(List<Fragment> fragments, List<Block> otherBlocks, SSU2Sender peer) throws IOException {
        // calculate data size
        int numFragments = fragments.size();
        int dataSize = 0;
        // No floor: the packet carries the highest priority of what is in it.
        // Seeded at PRIORITY_MEDIUM, the PARTICIPATING class (200) was
        // unreachable for an SSU2 data packet, so a packet carrying only transit
        // fragments was stamped 400 and queued beside our own medium-priority
        // router traffic - see dataPacketPriority().
        int priority = 0;
        for (int i = 0; i < numFragments; i++) {
            Fragment frag = fragments.get(i);
            OutboundMessageState state = frag.state;
            int pri = state.getPriority();
            if (pri > priority)
                priority = pri;
            dataSize += fragmentDataSize(state.fragmentSize(frag.num), frag.num);
        }

        // calculate size available for acks
        int currentMTU = peer.getMTU();
        int availableForAcks = currentMTU - dataSize - dataPacketOverhead(peer.isIPv6()) - otherBlocksSize(otherBlocks);
        // includes UDP header
        int ipHeaderSize = dataPacketHeaderSize(peer.isIPv6());

        // make the packet
        // IOE thrown from here if peer is dead
        long pktNum = peer.getNextPacketNumber();
        UDPPacket packet = buildShortPacketHeader(peer.getSendConnID(), pktNum, DATA_FLAG_BYTE);
        DatagramPacket pkt = packet.getPacket();
        byte[] data = pkt.getData();
        int off = SHORT_HEADER_SIZE;

        // ok, now for the body...
        BlockPool pool = _blockPool.get();
        List<Block> blocks = pool.blocks;
        blocks.clear();
        // payload only
        int sizeWritten = 0;

        // add the acks
        if (hasRoomForAckBlock(availableForAcks)) {
            int maxRanges = maxAckRanges(availableForAcks);
            Block block = peer.getReceivedMessages().toAckBlock(maxRanges);
            if (block != null) {
                blocks.add(block);
                int sz = block.getTotalLength();
                off += sz;
                sizeWritten += sz;
                if (_log.shouldDebug())
                    _log.debug("[SSU] Sending ACKs -> " + block + " * Router: " + peer.getRemoteHostId());
            }
        } else if (_log.shouldDebug()) {
            _log.debug("[SSU] No room for ACKs -> MTU: " + currentMTU + "B"
                       + " * Data: " + dataSize + "B * Available: " + availableForAcks + "B");
        }

        // now write each fragment
        for (int i = 0; i < numFragments; i++) {
            Fragment frag = fragments.get(i);
            OutboundMessageState state = frag.state;
            int fragment = frag.num;
            int count = state.getFragmentCount();
            Block block;
            if (isSingleFragment(fragment, count))
                block = pool.acquireI2NP(state);
            else if (fragment == 0)
                block = pool.acquireFirstFrag(state);
            else
                block = pool.acquireFollowFrag(state, fragment);
            blocks.add(block);
            int sz = block.getTotalLength();
            off += sz;
            sizeWritten += sz;
        }

        // now the other blocks, if any
        boolean hasTermination = false;
        if (otherBlocks != null) {
            for (Block block : otherBlocks) {
                blocks.add(block);
                int sz = block.getTotalLength();
                off += sz;
                sizeWritten += sz;
                if (block.getType() == SSU2Payload.BLOCK_TERMINATION)
                    hasTermination = true;
            }
        }

        // DateTime block every so often, if room
        // not allowed after termination
        if (!hasTermination &&
            isDateTimeSendPeriod(pktNum) &&
            fitsDateTimeBlock(ipHeaderSize, sizeWritten, currentMTU)) {
            Block block = new SSU2Payload.DateTimeBlock(_context);
            blocks.add(block);
            off += 7;
            sizeWritten += 7;
        }

        Block block = getPadding(ipHeaderSize + SHORT_HEADER_SIZE + sizeWritten + MAC_LEN, currentMTU);
        if (block != null) {
            blocks.add(block);
            int sz = block.getTotalLength();
            off += sz;
        }
        SSU2Payload.writePayload(data, SHORT_HEADER_SIZE, blocks);
        pkt.setLength(off);
        int length = off + ipHeaderSize;

        // ack immediate flag
        if (numFragments > 0) {
            data[SHORT_HEADER_FLAGS_OFFSET] = peer.getFlags();
        }

        encryptDataPacket(packet, peer.getSendCipher(), pktNum, peer.getSendHeaderEncryptKey1(), peer.getSendHeaderEncryptKey2());
        setTo(packet, peer.getRemoteIPAddress(), peer.getRemotePort());
        // Tracked limitation (ticket #2675): this oversize check runs after
        // the payload was laid out against currentMTU, so a peer whose MTU was
        // lowered between getMTU() and here can still produce a packet larger
        // than its current MTU. The peer retransmits, so the window is a
        // spurious retransmit rather than a stall. The same overshoot happens
        // on a switch between IPv4 and IPv6, where the header size changes
        // after the payload budget was computed.
        off += MAC_LEN;
        if (_log.shouldDebug()) {
            String oversize = oversizeLine(off, ipHeaderSize, currentMTU, dataSize, fragments.size(), true);
            if (oversize != null) {
                _log.debug(oversize);
            }
        } else if (_log.shouldInfo()) {
            String oversize = oversizeLine(off, ipHeaderSize, currentMTU, dataSize, fragments.size(), false);
            if (oversize != null) {
                _log.info(oversize);
            }
        }
        packet.setPriority(dataPacketPriority(priority));
        if (fragments.isEmpty()) {
            SSU2Bitfield acked = peer.getAckedMessages();
            // null for a destroyed session, which has no acks left to record
            if (acked != null) {
                try {
                    acked.set(pktNum); // not ack-eliciting
                } catch (IndexOutOfBoundsException e) {
                    // shift too big, ignore, we're dead or about to be
                }
            }
            packet.markType(1);
            packet.setFragmentCount(-1);
            packet.setMessageType(TYPE_ACK);
        } else {
            // No copy. The only fragment-carrying caller, OutboundMessageFragments,
            // builds a fresh list for each packet in the volley and drops it here,
            // and every other caller passes an empty list - the copy this comment
            // used to justify was one ArrayList per outbound data packet
            peer.fragmentsSent(pktNum, length, fragments);
        }
        pool.release(blocks);
        return packet;
    }

    /**
     * <p>The line for a DATA packet that came out larger than the peer's current
     * MTU, or null when the packet fits. Both log levels ask the same question:
     * the info arm used to skip the comparison entirely and call every packet it
     * built oversize - 49,844 of them in a 14-minute ring, 9 % of everything at
     * INFO or above, on a router whose packets fit.
     * <p>
     * The packet is sent anyway. The peer retransmits what it cannot take, so
     * the cost is a spurious retransmit, and the line says so rather than
     * leaving the reader to work out what the router did.
     *
     * @param packetBytes bytes of packet, the MAC included
     * @param headerBytes bytes of IP and UDP header counted against the MTU
     * @param mtu the peer's current MTU, in bytes
     * @param dataSize payload bytes the packet carries
     * @param fragments fragments the payload was split into
     * @param detailed true to add the payload breakdown, at the lower level
     * @return the line to log, or null if the packet fits the MTU
     * @since 0.9.72+
     */
    static String oversizeLine(int packetBytes, int headerBytes, int mtu, int dataSize,
                               int fragments, boolean detailed) {
        if (packetBytes + headerBytes <= mtu) {
            return null;
        }
        String line = "[SSU] Packet larger than the peer's current MTU -> Sending it anyway" +
                      " * MTU: " + mtu + " bytes * Packet: " + packetBytes +
                      " bytes * Header: " + headerBytes + " bytes";
        if (detailed) {
            line += "\n* Data: " + dataSize + " bytes * Fragments: " + fragments;
        }
        return line;
    }

    /**
     * <p>A DATA packet with padding only.
     * We use this for keepalive purposes.
     *
     * @param peer the destination session
     * @return ready to send packet, or null if padding did not fit
     * @throws IOException if peer is dead
     */
    public UDPPacket buildPing(PeerState2 peer) throws IOException {
        // IOE thrown from here if peer is dead
        long pktNum = peer.getNextPacketNumber();
        UDPPacket packet = buildShortPacketHeader(peer.getSendConnID(), pktNum, DATA_FLAG_BYTE);
        DatagramPacket pkt = packet.getPacket();
        byte[] data = pkt.getData();
        int off = SHORT_HEADER_SIZE;
        // plenty of room
        Block block = getPadding(0, 1280);
        if (block == null) {return null;}
        List<Block> blocks = Collections.singletonList(block);
        off += block.getTotalLength();
        SSU2Payload.writePayload(data, SHORT_HEADER_SIZE, blocks);
        pkt.setLength(off);
        encryptDataPacket(packet, peer.getSendCipher(), pktNum, peer.getSendHeaderEncryptKey1(), peer.getSendHeaderEncryptKey2());
        setTo(packet, peer.getRemoteIPAddress(), peer.getRemotePort());
        packet.setPriority(PRIORITY_MEDIUM);
        try {
            peer.getAckedMessages().set(pktNum); // not ack-eliciting
        } catch (IndexOutOfBoundsException e) {
            // shift too big, ignore, we're dead or about to be
        }
        return packet;
    }

    /**
     * <p>Build the ack packet.
     * An ack packet is just a data packet with no data.
     * See buildPacket() for format.
     *
     * @param peer the destination session
     * @return ready to send packet, non-null
     * @throws IOException if peer is dead
     */
    public UDPPacket buildACK(PeerState2 peer) throws IOException {
        return buildPacket(Collections.<Fragment>emptyList(), peer);
    }

    /**
     * <p>Build a data packet with a termination block.
     * This will also include acks, a new token block, and padding.
     *
     * @param reason termination reason code (0-255), also recorded on the peer
     * @param peer the session being destroyed
     * @return ready to send packet, non-null
     * @throws IOException if peer is dead
     */
    public UDPPacket buildSessionDestroyPacket(int reason, SSU2Sender peer) throws IOException {
            if (_log.shouldDebug()) {
                _log.debug("[SSU] Sending termination " + reason + " to : " + peer);
            }
        peer.setDestroyReason(reason);
        List<Block> blocks = new ArrayList<>(2);
        if (peer.isIPv6() || !_transport.isSymNatted()) {
            // update token
            EstablishmentManager.Token token = _transport.getEstablisher().getInboundToken(peer.getRemoteHostId());
            Block block = new SSU2Payload.NewTokenBlock(token);
            blocks.add(block);
        }
        Block block = new SSU2Payload.TerminationBlock(reason, peer.getReceivedMessages().getHighestSet());
        blocks.add(block);
        UDPPacket packet = buildPacket(Collections.<Fragment>emptyList(), blocks, peer);
        packet.setMessageType(TYPE_DESTROY);
        return packet;
    }

    /**
     * <p>Build a new SessionRequest packet for the given peer, encrypting it
     * as necessary.
     *
     * @param state the outbound establish state carrying conn IDs, version, and keys
     * @return ready to send packet, non-null
     */
    public UDPPacket buildTokenRequestPacket(OutboundEstablishState2 state) {
        long n = _context.random().signedNextInt() & 0xFFFFFFFFL;
        UDPPacket packet = buildLongPacketHeader(state.getSendConnID(), n, TOKEN_REQUEST_FLAG_BYTE,
                                                 state.getRcvConnID(), 0, state.getVersion());
        DatagramPacket pkt = packet.getPacket();
        pkt.setLength(LONG_HEADER_SIZE);
        byte[] introKey = state.getSendHeaderEncryptKey1();
        encryptTokenRequest(packet, introKey, n, introKey, introKey);
        pkt.setSocketAddress(state.getSentAddress());
        packet.setMessageType(TYPE_SREQ);
        packet.setPriority(PRIORITY_HIGH);
        state.tokenRequestSent(pkt);
        return packet;
    }

    /**
     * <p>Build a new SessionRequest packet for the given peer, encrypting it
     * as necessary.
     *
     * @param state the outbound establish state carrying conn IDs, token, and keys
     * @return ready to send packet, non-null
     */
    public UDPPacket buildSessionRequestPacket(OutboundEstablishState2 state) {
        long n = _context.random().signedNextInt() & 0xFFFFFFFFL;
        UDPPacket packet = buildLongPacketHeader(state.getSendConnID(), n, SESSION_REQUEST_FLAG_BYTE,
                                                 state.getRcvConnID(), state.getToken(), state.getVersion());
        DatagramPacket pkt = packet.getPacket();
        pkt.setLength(LONG_HEADER_SIZE);
        byte[] introKey = state.getSendHeaderEncryptKey1();
        byte[] sentIP = state.getSentIP();
        boolean isIPv6 = sentIP != null && sentIP.length == 16;
        encryptSessionRequest(packet, state.getHandshakeState(), isIPv6, state.getMTU(), introKey, introKey,
                              state.needIntroduction(), state.getVersion(), state.getRemoteIdentity().getHash());
        pkt.setSocketAddress(state.getSentAddress());
        packet.setMessageType(TYPE_SREQ);
        packet.setPriority(PRIORITY_HIGH);
        state.requestSent(pkt);
        return packet;
    }

    /**
     * <p>Build a new SessionCreated packet for the given peer, encrypting it
     * as necessary.
     *
     * @param state the inbound establish state carrying conn IDs and keys
     * @return ready to send packet, non-null
     */
    public UDPPacket buildSessionCreatedPacket(InboundEstablishState2 state) {
        long n = _context.random().signedNextInt() & 0xFFFFFFFFL;
        UDPPacket packet = buildLongPacketHeader(state.getSendConnID(), n, SESSION_CREATED_FLAG_BYTE,
                                                 state.getRcvConnID(), 0, state.getVersion());
        DatagramPacket pkt = packet.getPacket();

        byte[] sentIP = state.getSentIP();
        pkt.setLength(LONG_HEADER_SIZE);
        int port = state.getSentPort();
        encryptSessionCreated(packet, state.getHandshakeState(), state.getMTU(), state.getSendHeaderEncryptKey1(),
                              state.getSendHeaderEncryptKey2(), state.getSentRelayTag(),
                              null, // state.getNextToken(), // send with termination only
                              sentIP, port, state.getVersion());
        pkt.setSocketAddress(state.getSentAddress());
        packet.setMessageType(TYPE_CREAT);
        packet.setPriority(PRIORITY_HIGH);
        state.createdPacketSent(pkt);
        return packet;
    }

    /**
     * <p>Build a new Retry packet for the given peer, encrypting it
     * as necessary.
     *
     * @param state the inbound establish state carrying conn IDs and keys
     * @param terminationCode 0 normally, nonzero to send termination block
     * @return ready to send packet, non-null
     */
    public UDPPacket buildRetryPacket(InboundEstablishState2 state, int terminationCode) {
        long n = _context.random().signedNextInt() & 0xFFFFFFFFL;
        long token = terminationCode == 0 ? state.getToken() : 0;
        UDPPacket packet = buildLongPacketHeader(state.getSendConnID(), n, RETRY_FLAG_BYTE,
                                                 state.getRcvConnID(), token, state.getVersion());
        DatagramPacket pkt = packet.getPacket();

        byte[] sentIP = state.getSentIP();
        pkt.setLength(LONG_HEADER_SIZE);
        int port = state.getSentPort();
        byte[] introKey = state.getSendHeaderEncryptKey1();
        encryptRetry(packet, introKey, n, introKey, introKey,
                     sentIP, port, terminationCode);
        pkt.setSocketAddress(state.getSentAddress());
        packet.setMessageType(TYPE_CREAT);
        packet.setPriority(PRIORITY_HIGH);
        state.retryPacketSent();
        return packet;
    }

    /**
     * <p>Build a new Retry packet with a termination code, for a rejection
     * direct from the EstablishmentManager. No InboundEstablishState2 required.
     *
     * @param to remote address family, supplying the IP and port for the address block
     * @param toAddr socket address to send the packet to
     * @param destID destination connection ID, or 0 when unknown
     * @param srcID our connection ID for the reply
     * @param version SSU2 protocol version of the peer
     * @param terminationCode must be greater than zero
     * @return ready to send packet, non-null
     * @since 0.9.57
     */
    public UDPPacket buildRetryPacket(RemoteHostId to, SocketAddress toAddr, long destID, long srcID, int version, int terminationCode) {
        long n = _context.random().signedNextInt() & 0xFFFFFFFFL;
        UDPPacket packet = buildLongPacketHeader(destID, n, RETRY_FLAG_BYTE, srcID, 0, version);
        DatagramPacket pkt = packet.getPacket();
        pkt.setLength(LONG_HEADER_SIZE);
        byte[] introKey = _transport.getSSU2StaticIntroKey();
        encryptRetry(packet, introKey, n, introKey, introKey,
                     to.getIP(), to.getPort(), terminationCode);
        pkt.setSocketAddress(toAddr);
        packet.setMessageType(TYPE_CREAT);
        packet.setPriority(PRIORITY_MEDIUM);
        return packet;
    }

    /**
     * <p>Build a new series of SessionConfirmed packets for the given peer,
     * encrypting it as necessary.
     * <p>
     * If the RI is large enough that it is fragmented, this will still only return
     * a single Session Confirmed message. The remaining RI blocks will be passed to
     * the establish state via confirmedPacketsSent(), and the state will
     * transmit them via the new PeerState2.
     *
     * @param state the outbound establish state carrying conn IDs, keys, and MTU
     * @param ourInfo the RouterInfo to send, gzipped here if it shrinks
     * @return ready to send packets, non-null
     */
    public UDPPacket[] buildSessionConfirmedPackets(OutboundEstablishState2 state, RouterInfo ourInfo) {
        boolean gzip = false;
        byte[] info = ourInfo.toByteArray();
        int mtu = state.getMTU();
        byte[] toIP = state.getSentIP();
        // 20 + 8 + 16 + 32 + 16 + 16 + 3 + 2 = 113
        // 40 + 8 + 16 + 32 + 16 + 16 + 3 + 2 = 133
        int overhead = (toIP.length == 16 ? IPV6_HEADER_SIZE : IP_HEADER_SIZE) +
                       UDP_HEADER_SIZE + SHORT_HEADER_SIZE + KEY_LEN + MAC_LEN + MAC_LEN +
                       SSU2Payload.BLOCK_HEADER_SIZE + 2;  // RIBlock flags
        int max = mtu - overhead;

        int numFragments = info.length / max;
        if (numFragments * max != info.length)
            numFragments++;

        // try to reduce bandwidth and leave room for other blocks by gzipping
        // if it is large, even if it would strictly fit
        if (numFragments > 1 || info.length > 1000) {
            byte[] gzipped = DataHelper.compress(info, 0, info.length, DataHelper.MAX_COMPRESSION);
            if (gzipped.length < info.length) {
                if (_log.shouldInfo())
                    _log.info("[SSU] Gzipping RouterInfo -> Max is " + max + " bytes"
                              + " * Size was " + info.length + " bytes"
                              + " * Size now is " + gzipped.length + " bytes");
                gzip = true;
                info = gzipped;
                numFragments = info.length / max;
                if (numFragments * max != info.length)
                    numFragments++;
            }
        }

        if (numFragments > 1) {
            if (numFragments > MAX_RIBLOCK_FRAGMENTS)
                throw new IllegalArgumentException();
            if (_log.shouldInfo())
                _log.info("[SSU] RouterInfo size " + info.length + " bytes requires " + numFragments + " packets");
        }

        // one big block
        SSU2Payload.RIBlock block = new SSU2Payload.RIBlock(info,  0, info.length,
                                                            false, gzip, 0, 1);
        UDPPacket[] packets;
        if (numFragments > 1) {
            packets = buildSessionConfirmedPackets(state, block);
        } else {
            packets = new UDPPacket[1];
            packets[0] = buildSessionConfirmedPacket(state, block);
        }
        state.confirmedPacketsSent(packets);
        return packets;
    }

    /**
     * <p>Build a single new SessionConfirmed packet for the given peer, unfragmented.
     *
     * @param state the in-progress outbound handshake state, source of the
     *              connection ID, header encryption keys, MTU and destination
     *              address
     * @param block the RouterInfo payload block to carry, not fragmented
     * @return ready to send packet, non-null
     */
    private UDPPacket buildSessionConfirmedPacket(OutboundEstablishState2 state, SSU2Payload.RIBlock block) {
        UDPPacket packet = buildShortPacketHeader(state.getSendConnID(), 0, SESSION_CONFIRMED_FLAG_BYTE);
        DatagramPacket pkt = packet.getPacket();
        pkt.setLength(SHORT_HEADER_SIZE);
        boolean isIPv6 = state.getSentIP().length == 16;
        encryptSessionConfirmed(packet, state.getHandshakeState(), state.getMTU(), 1, 0, isIPv6,
                                state.getSendHeaderEncryptKey1(), state.getSendHeaderEncryptKey2(), block,
                                null); // state.getNextToken());  // send with termination only
        pkt.setSocketAddress(state.getSentAddress());
        packet.setMessageType(TYPE_CONF);
        packet.setPriority(PRIORITY_HIGH);
        return packet;
    }

    /**
     * <p>Build all the fragmented SessionConfirmed packets.
     *
     * @param state the in-progress outbound handshake state, source of the
     *              connection ID, header encryption keys, MTU and destination
     *              address
     * @param block the RouterInfo payload block to split across the packets
     * @return one packet per fragment, in fragment order, non-null
     */
    private UDPPacket[] buildSessionConfirmedPackets(OutboundEstablishState2 state, SSU2Payload.RIBlock block) {
        UDPPacket packet0 = buildShortPacketHeader(state.getSendConnID(), 0, SESSION_CONFIRMED_FLAG_BYTE);
        DatagramPacket pkt = packet0.getPacket();
        byte[] data0 = pkt.getData();
        int off = pkt.getOffset();
        boolean isIPv6 = state.getSentIP().length == 16;
        // actually IP and UDP overhead
        int ipOverhead = (isIPv6 ? IPV6_HEADER_SIZE : IP_HEADER_SIZE) + UDP_HEADER_SIZE;
        // first packet, no new token block or padding
        int overhead = ipOverhead +
                       SHORT_HEADER_SIZE + KEY_LEN + MAC_LEN + MAC_LEN;
        int mtu = state.getMTU();
        int blockSize = block.getTotalLength();
        // how much of the ri block we can fit in the first packet
        int first = mtu - overhead;
        // how much of the ri block we can fit in additional packets
        int maxAddl = mtu - (ipOverhead + SHORT_HEADER_SIZE);
        // how much data fits in a packet
        int max = mtu - ipOverhead;
        int remaining = blockSize - first;
        int addPadding = sessionConfirmedPadding(remaining, maxAddl);
        remaining += addPadding;
        int count = 1 + ((remaining + maxAddl - 1) / maxAddl);
        // The padding is only there to keep the last fragment off the minimum
        // size, so give it up before giving up the handshake over the count.
        if (count > MAX_RIBLOCK_FRAGMENTS && addPadding > 0) {
            remaining -= addPadding;
            addPadding = 0;
            count = 1 + ((remaining + maxAddl - 1) / maxAddl);
        }
        if (count > MAX_RIBLOCK_FRAGMENTS) {
            if (_log.shouldWarn())
                _log.warn("[SSU] SessionConfirmed needs " + count +
                          " fragments -> The field holds " + MAX_RIBLOCK_FRAGMENTS);
            throw new IllegalArgumentException("SessionConfirmed needs " + count + " fragments");
        }

        // put jumbo into the first packet, we will put data0 back below
        byte[] jumbo = new byte[overhead + addPadding + block.getTotalLength()];
        System.arraycopy(data0, off, jumbo, 0, SHORT_HEADER_SIZE);
        pkt.setData(jumbo);
        pkt.setLength(SHORT_HEADER_SIZE);
        byte[] hdrKey1 = state.getSendHeaderEncryptKey1();
        byte[] hdrKey2 = state.getSendHeaderEncryptKey2();
        encryptSessionConfirmed(packet0, state.getHandshakeState(), state.getMTU(), count, addPadding, isIPv6,
                                hdrKey1, hdrKey2, block, state.getNextToken());
        int total = pkt.getLength();
        if (_log.shouldInfo())
            _log.info("[SSU] Building " + count + " fragmented SessionConfirmed packets -> " +
                      "Max data: " + max + " bytes" +
                      "\n* RouterInfo block size: " + blockSize + " bytes" +
                      " * Total data size: " + total + " bytes");

        // fix up packet0 by putting the byte array back
        // and encrypting the header
        System.arraycopy(jumbo, 0, data0, off, max);
        pkt.setData(data0);
        pkt.setLength(max);
        pkt.setSocketAddress(state.getSentAddress());
        SSU2Header.encryptShortHeader(packet0, hdrKey1, hdrKey2);
        packet0.setMessageType(TYPE_CONF);
        packet0.setPriority(PRIORITY_HIGH);
        List<UDPPacket> rv = new ArrayList<>(4);
        rv.add(packet0);

        // build all the remaining packets
        // set frag field in header and encrypt headers
        // these headers are not bound to anything with mixHash(),
        // but if anything changes the header will not decrypt correctly
        int pktnum = 0;
        for (int i = max; i < total; i += max - SHORT_HEADER_SIZE) {
            // all packets have packet number 0
            UDPPacket packet = buildShortPacketHeader(state.getSendConnID(), 0, SESSION_CONFIRMED_FLAG_BYTE);
            pkt = packet.getPacket();
            byte[] data = pkt.getData();
            off = pkt.getOffset();
            int len = Math.min(max - SHORT_HEADER_SIZE, total - i);
            System.arraycopy(jumbo, i, data, off + SHORT_HEADER_SIZE, len);
            data[off + SHORT_HEADER_FLAGS_OFFSET] = (byte) (((++pktnum) << 4) | count);  // fragment n of numFragments
            // A short-header message must carry at least MIN_DATA_LEN (40) bytes,
            // so a tail fragment this short may be dropped by the peer. Throttled:
            // a builder bug here repeats on every fragmented handshake
            if (len < MIN_DATA_LEN - SHORT_HEADER_SIZE)
                _log.errorThrottled("ssu-short-confirmed",
                                    "[SSU] SessionConfirmed fragment is below the minimum -> Sending it anyway"
                                    + "\n* Payload: " + len + " bytes"
                                    + "\n* Minimum: " + (MIN_DATA_LEN - SHORT_HEADER_SIZE) + " bytes"
                                    + "\n* Fragment: " + pktnum + " of " + count);
            pkt.setLength(len + SHORT_HEADER_SIZE);
            SSU2Header.encryptShortHeader(packet, hdrKey1, hdrKey2);
            pkt.setSocketAddress(state.getSentAddress());
            packet.setMessageType(TYPE_CONF);
            packet.setPriority(PRIORITY_HIGH);
            rv.add(packet);
        }
        if (_log.shouldInfo()) {
            for (int i = 0; i < rv.size(); i++) {
                _log.info("[SSU] Built packet -> Index: " + i +
                          " * Size: " + rv.get(i).getPacket().getLength() + " bytes");
            }
        }
        if (rv.size() != count)
            throw new IllegalStateException("Count " + count + " != size " + rv.size());
        return rv.toArray(new UDPPacket[count]);
    }

    /**
     * <p>Padding to append to a fragmented SessionConfirmed so that its last
     * fragment is not too small to decrypt. A short header cannot be decrypted at
     * all, so every fragment has to carry at least 24 bytes of data - the size the
     * build loop below checks for.
     * <p>The remainder is taken against {@code maxAddl}, the payload of a
     * follow-on packet, because that is what the loop packs the data out at.
     * Taking it against the larger per-packet figure reports a remainder up to
     * {@link SSU2Util#SHORT_HEADER_SIZE} bytes away from the fragment actually
     * sent, so a final fragment of 1 to 15 bytes goes out unguarded - and, at the
     * other end, a remainder of zero is a full fragment, not an empty one, and
     * needs no padding at all.
     * <p>Package-private and static so the sizing rule is testable without a
     * handshake in progress.
     *
     * @param remaining bytes of the RouterInfo block left for the follow-on
     *                  packets, more than zero
     * @param maxAddl payload of one follow-on packet, the MTU less the IP, UDP
     *                and short-header overhead
     * @return bytes of padding block to append, including its 3-byte header, or 0
     *         if the last fragment is already large enough
     * @since 0.9.72+
     */
    static int sessionConfirmedPadding(int remaining, int maxAddl) {
        int lastPktSize = remaining % maxAddl;
        if (lastPktSize == 0)
            lastPktSize = maxAddl;
        return lastPktSize < 24 ? 3 + 24 - lastPktSize : 0;
    }

    /**
     * <p>Build a packet as Alice, to Bob to begin a  peer test.
     * In-session, message 1.
     *
     * @param signedData flag + signed data
     * @param bob the destination session
     * @return ready to send packet, non-null
     * @throws IOException if peer is dead
     */
    public UDPPacket buildPeerTestFromAlice(byte[] signedData, PeerState2 bob) throws IOException {
        Block block = new SSU2Payload.PeerTestBlock(1, 0, null, signedData);
        UDPPacket rv = buildPacket(Collections.<Fragment>emptyList(), Collections.singletonList(block), bob);
        rv.setMessageType(TYPE_TFA);
        return rv;
    }

    /**
     * <p>Build a packet as Alice to Charlie.
     * Out-of-session, message 6.
     *
     * @param toIP Charlie's IP, taken from the introducer that gave us Bob's
     *             current address; may be an IPv6 address
     * @param toPort Charlie's port, from that same introducer
     * @param introKey static introduction key used to encrypt the packet
     * @param sendID our connection ID
     * @param rcvID Charlie's connection ID
     * @param signedData flag + signed data
     * @return ready to send packet, non-null
     */
    public UDPPacket buildPeerTestFromAlice(InetAddress toIP, int toPort, SessionKey introKey,
                                            long sendID, long rcvID, byte[] signedData) {
        long n = _context.random().signedNextInt() & 0xFFFFFFFFL;
        long token = _context.random().nextLong();
        UDPPacket packet = buildLongPacketHeader(sendID, n, PEER_TEST_FLAG_BYTE, rcvID, token, PROTOCOL_VERSION);
        Block block = new SSU2Payload.PeerTestBlock(6, 0, null, signedData);
        byte[] ik = introKey.getData();
        packet.getPacket().setLength(LONG_HEADER_SIZE);
        encryptPeerTest(packet, ik, n, ik, ik, toIP.getAddress(), toPort, block);
        setTo(packet, toIP, toPort);
        packet.setMessageType(TYPE_TFA);
        packet.setPriority(PRIORITY_MEDIUM);
        return packet;
    }

    /**
     * <p>Build a packet as Bob to Alice, with the response from Charlie,
     * or a rejection by Bob.
     * In-session, message 4.
     *
     * @param code peer test response code from Charlie, or Bob's rejection code
     * @param charlieHash fake hash (all zeros) if rejected by bob
     * @param signedData flag + signed data
     * @param alice the destination session
     * @return ready to send packet, non-null
     * @throws IOException if peer is dead
     */
    public UDPPacket buildPeerTestToAlice(int code, Hash charlieHash, byte[] signedData, PeerState2 alice) throws IOException {
        return buildPeerTestToAlice(code, charlieHash, signedData, null, alice);
    }

    /**
     * <p>Build a packet as Bob to Alice, with the response from Charlie,
     * or a rejection by Bob.
     * In-session, message 4.
     *
     * @param code peer test response code from Charlie, or Bob's rejection code
     * @param charlieHash fake hash (all zeros) if rejected by bob
     * @param signedData flag + signed data
     * @param riBlock to include, may be null
     * @param alice the destination session
     * @return ready to send packet, non-null
     * @throws IOException if peer is dead
     * @since 0.9.57
     */
    public UDPPacket buildPeerTestToAlice(int code, Hash charlieHash, byte[] signedData, Block riBlock, PeerState2 alice) throws IOException {
        Block block = new SSU2Payload.PeerTestBlock(4, code, charlieHash, signedData);
        List<Block> blocks;
        if (riBlock != null) {
            // RouterInfo must be first
            blocks = new ArrayList<>(2);
            blocks.add(riBlock);
            blocks.add(block);
        } else {
            blocks = Collections.singletonList(block);
        }
        UDPPacket rv = buildPacket(Collections.<Fragment>emptyList(), blocks, alice);
        rv.setMessageType(TYPE_TTA);
        return rv;
    }

    /**
     * <p>Build a packet as Charlie to Alice.
     * Out-of-session, messages 5 and 7.
     *
     * @param aliceIP Alice's IP, taken from the peer test we are replying to
     * @param alicePort Alice's port, from that same peer test
     * @param introKey static introduction key used to encrypt the packet
     * @param firstSend {@code true} for message 5, {@code false} for the message 7 retry
     * @param sendID our connection ID
     * @param rcvID Alice's connection ID
     * @param signedData flag + signed data
     * @return ready to send packet, non-null
     */
    public UDPPacket buildPeerTestToAlice(InetAddress aliceIP, int alicePort, SessionKey introKey,
                                          boolean firstSend,
                                          long sendID, long rcvID, byte[] signedData) {
        long n = _context.random().signedNextInt() & 0xFFFFFFFFL;
        long token = _context.random().nextLong();
        UDPPacket packet = buildLongPacketHeader(sendID, n, PEER_TEST_FLAG_BYTE, rcvID, token, PROTOCOL_VERSION);
        int msgNum = firstSend ? 5 : 7;
        Block block = new SSU2Payload.PeerTestBlock(msgNum, 0, null, signedData);
        byte[] ik = introKey.getData();
        packet.getPacket().setLength(LONG_HEADER_SIZE);
        encryptPeerTest(packet, ik, n, ik, ik, aliceIP.getAddress(), alicePort, block);
        setTo(packet, aliceIP, alicePort);
        packet.setMessageType(TYPE_TTA);
        packet.setPriority(PRIORITY_MEDIUM);
        return packet;
    }

    /**
     * <p>Build a packet as Bob to Charlie to help test Alice.
     * In-session, message 2.
     *
     * @param aliceHash hash of Alice's transient key, or all zeros if Alice is unknown
     * @param signedData flag + signed data
     * @param riBlock to include, may be null
     * @param charlie the destination session
     * @return ready to send packet, non-null
     * @throws IOException if peer is dead
     */
    public UDPPacket buildPeerTestToCharlie(Hash aliceHash, byte[] signedData, Block riBlock, PeerState2 charlie) throws IOException {
        Block block = new SSU2Payload.PeerTestBlock(2, 0, aliceHash, signedData);
        List<Block> blocks;
        if (riBlock != null) {
            // RouterInfo must be first
            blocks = new ArrayList<>(2);
            blocks.add(riBlock);
            blocks.add(block);
        } else {
            blocks = Collections.singletonList(block);
        }
        UDPPacket rv = buildPacket(Collections.<Fragment>emptyList(), blocks, charlie);
        rv.setMessageType(TYPE_TBC);
        return rv;
    }

    /**
     * <p>Build a packet as Charlie to Bob verifying that we will help test Alice.
     * In-session, message 3.
     *
     * @param code peer test response code relayed from Charlie to Bob
     * @param signedData flag + signed data
     * @param bob the destination session
     * @return ready to send packet, non-null
     * @throws IOException if peer is dead
     */
    public UDPPacket buildPeerTestToBob(int code, byte[] signedData, PeerState2 bob) throws IOException {
        Block block = new SSU2Payload.PeerTestBlock(3, code, null, signedData);
        UDPPacket rv = buildPacket(Collections.<Fragment>emptyList(), Collections.singletonList(block), bob);
        rv.setMessageType(TYPE_TCB);
        return rv;
    }

    /**
     * <p>From Alice to Bob.
     * In-session.
     *
     * @param signedData flag + signed data
     * @param bob the destination session
     * @return non-null
     * @throws IOException if peer is dead
     */
    UDPPacket buildRelayRequest(byte[] signedData, PeerState2 bob) throws IOException {
        Block block = new SSU2Payload.RelayRequestBlock(signedData);
        UDPPacket rv = buildPacket(Collections.<Fragment>emptyList(), Collections.singletonList(block), bob);
        rv.setMessageType(TYPE_RREQ);
        rv.setPriority(PRIORITY_HIGH);
        return rv;
    }

    /**
     * <p>From Bob to Charlie.
     * In-session.
     *
     * @param signedData flag + alice hash + signed data
     * @param riBlock to include, may be null
     * @param charlie the destination session
     * @return non-null
     * @throws IOException if peer is dead
     */
    UDPPacket buildRelayIntro(byte[] signedData, Block riBlock, PeerState2 charlie) throws IOException {
        Block block = new SSU2Payload.RelayIntroBlock(signedData);
        List<Block> blocks;
        if (riBlock != null) {
            // RouterInfo must be first
            blocks = new ArrayList<>(2);
            blocks.add(riBlock);
            blocks.add(block);
        } else {
            blocks = Collections.singletonList(block);
        }
        UDPPacket rv = buildPacket(Collections.<Fragment>emptyList(), blocks, charlie);
        rv.setMessageType(TYPE_INTRO);
        return rv;
    }

    /**
     * <p>From Charlie to Bob or Bob to Alice.
     * In-session.
     *
     * @param signedData flag + response code + signed data + optional token
     * @param state Alice or Bob
     * @return non-null
     * @throws IOException if peer is dead
     */
    UDPPacket buildRelayResponse(byte[] signedData, PeerState2 state) throws IOException {
        Block block = new SSU2Payload.RelayResponseBlock(signedData);
        UDPPacket rv = buildPacket(Collections.<Fragment>emptyList(), Collections.singletonList(block), state);
        rv.setMessageType(TYPE_RESP);
        return rv;
    }

    /**
     * <p>Out-of-session, containing a RelayResponse block.
     *
     * @param to the peer's IP address
     * @param port the peer's port
     * @param introKey static introduction key used to encrypt the packet
     * @param sendID our connection ID
     * @param rcvID the peer's connection ID
     * @param signedData flag + response code + signed data + optional token
     * @return ready to send packet, non-null
     */
    public UDPPacket buildHolePunch(InetAddress to, int port, SessionKey introKey,
                                    long sendID, long rcvID, byte[] signedData) {
        long n = _context.random().signedNextInt() & 0xFFFFFFFFL;
        long token = _context.random().nextLong();
        UDPPacket packet = buildLongPacketHeader(sendID, n, HOLE_PUNCH_FLAG_BYTE, rcvID, token, PROTOCOL_VERSION);
        Block block = new SSU2Payload.RelayResponseBlock(signedData);
        if (_log.shouldLog(Log.INFO))
            _log.info("[SSU] Sending relay HolePunch to " + to.getHostAddress() + ':' + port);

        byte[] ik = introKey.getData();
        packet.getPacket().setLength(LONG_HEADER_SIZE);
        encryptPeerTest(packet, ik, n, ik, ik, to.getAddress(), port, block);
        setTo(packet, to, port);
        packet.setMessageType(TYPE_PUNCH);
        packet.setPriority(PRIORITY_HIGH);
        return packet;
    }

    /**
     * <p>Build the header block of a long SSU2 packet.
     *
     * @param destID peer's connection ID we are addressing, or 0 when not yet
     *               known
     * @param pktNum 0 - 0xFFFFFFFF
     * @param type packet type flag byte, written to header offset 12
     * @param srcID our connection ID, for the peer to address its reply to
     * @param token token echoed back to the peer, or 0 for none; only
     *              meaningful for the handshake and test packet types
     * @param version SSU2 protocol version of the peer, written to header
     *                offset 13
     * @return a packet with the first 32 bytes filled in
     */
    private UDPPacket buildLongPacketHeader(long destID, long pktNum, byte type, long srcID, long token, int version) {
        UDPPacket packet = buildShortPacketHeader(destID, pktNum, type);
        writeLongHeader(packet.getPacket().getData(), srcID, token, version,
                        _context.router().getNetworkID());
        return packet;
    }

    /**
     * <p>Fills in the second half of a long SSU2 header, the half
     * {@link #buildShortPacketHeader} leaves out. Nothing needs to be zeroed
     * here: bytes 16-23 are the source connection ID and bytes 24-31 the token,
     * so the four writes below cover the range exactly, and the reserved long
     * header flags byte at offset 15 was zeroed with the short header. That
     * byte matters, because every long header is transmitted in full and a
     * handshake mixes it into the Noise hash and uses it as the additional data
     * of the payload MAC, so it has to be a fixed zero and not whatever the
     * previous packet left in the recycled {@link UDPPacket} buffer.
     *
     * @param data the packet buffer, at least {@link SSU2Util#LONG_HEADER_SIZE}
     *             bytes long, with the short header already written
     * @param srcID our connection ID, for the peer to address its reply to
     * @param token token echoed back to the peer, or 0 for none
     * @param version SSU2 protocol version of the peer, written to header
     *                offset 13
     * @param netID our network ID, written to header offset 14
     * @since 0.9.72+
     */
    static void writeLongHeader(byte[] data, long srcID, long token, int version, int netID) {
        data[VERSION_OFFSET] = (byte) version;
        data[NETID_OFFSET] = (byte) netID;
        DataHelper.toLong8(data, SRC_CONN_ID_OFFSET, srcID);
        DataHelper.toLong8(data, TOKEN_OFFSET, token);
    }

    /**
     * <p>Build the header block of a short SSU2 packet.
     *
     * @param destID peer's connection ID we are addressing, or 0 when not yet
     *               known
     * @param pktNum 0 - 0xFFFFFFFF
     * @param type packet type flag byte, written to header offset 12
     * @return a packet with the first 16 bytes filled in
     */
    private UDPPacket buildShortPacketHeader(long destID, long pktNum, byte type) {
        UDPPacket packet = UDPPacket.acquire(_context, false);
        writeShortHeader(packet.getPacket().getData(), destID, pktNum, type);
        return packet;
    }

    /**
     * <p>Write the 16-byte short header at the start of a packet buffer, zeroing
     * only the 3-byte flags field at 13-15, not the whole header and not the
     * whole {@link UDPPacket#MAX_PACKET_SIZE} buffer. The other 13 header bytes
     * are written here, and every byte from the end of the header to the
     * datagram length is written by its producer before the length is extended
     * over it, so nothing else in a recycled buffer is ever transmitted.
     * <p>
     * The flags field does have to be zeroed, because a producer may skip it: an
     * ack-only data packet writes no flags byte at all, as
     * {@link PeerState2#getFlags()} is only applied when there are fragments,
     * and a peer reads all 3 bytes ({@link SSU2Util#SHORT_HEADER_FLAGS_LEN}):
     * byte 13's low bit as the ack-immediate request, byte 13's nibbles as the
     * fragment number and total for a fragmented SessionConfirmed, and 14-15 as
     * reserved. Stale bytes there would go out as flags.
     *
     * @param data the packet buffer, at least {@link SSU2Util#SHORT_HEADER_SIZE}
     *             bytes long
     * @param destID peer's connection ID we are addressing, or 0 when not yet
     *               known
     * @param pktNum 0 - 0xFFFFFFFF
     * @param type packet type flag byte, written to header offset 12
     * @since 0.9.72+
     */
    static void writeShortHeader(byte[] data, long destID, long pktNum, byte type) {
        // the 3-byte flags field, the only header bytes no caller writes
        data[SHORT_HEADER_FLAGS_OFFSET] = 0;
        data[SHORT_HEADER_FLAGS_OFFSET + 1] = 0;
        data[SHORT_HEADER_FLAGS_OFFSET + 2] = 0;
        DataHelper.toLong8(data, DEST_CONN_ID_OFFSET, destID);
        DataHelper.toLong(data, PKT_NUM_OFFSET, PKT_NUM_LEN, pktNum);
        data[TYPE_OFFSET] = type;
    }

    /**
     * <p>Sets the destination address of the packet.
     *
     * @param packet the packet to set
     * @param ip the destination address
     * @param port the destination port
     */
    private static void setTo(UDPPacket packet, InetAddress ip, int port) {
        DatagramPacket pkt = packet.getPacket();
        pkt.setAddress(ip);
        pkt.setPort(port);
    }

    /**
     * <p>On-wire size of a handshake packet before padding: the IP and UDP
     * headers, the long header and ephemeral key, the PQ frame if any, the MAC,
     * and the payload blocks written so far. A version 4 session request fills
     * the minimum MTU with no padding at all - see
     * {@link PeerState2#MIN_MLKEM768_IPV4_MTU} - so that version needs the
     * exact figure to size its padding, while the others fit with room to
     * spare.
     *
     * @param isIPv6 the address family of the packet
     * @param blockLen total length of the payload blocks written so far
     * @param pqlen the PQ frame length from {@link SSU2Util#pqRequestExtra(int)}
     *              or {@link SSU2Util#pqCreatedExtra(int)}, 0 for version 2
     * @return the total on-wire size in bytes
     */
    static int handshakeWireSize(boolean isIPv6, int blockLen, int pqlen) {
        int size = blockLen + SESSION_HEADER_SIZE + pqlen + MAC_LEN;
        size += isIPv6 ? IPV6_HEADER_SIZE : IP_HEADER_SIZE;
        size += UDP_HEADER_SIZE;
        return size;
    }

    /**
     * <p>Offset within the packet, measured from the start of the long header,
     * where the plaintext payload blocks of a handshake message are staged.
     * Noise writes the ephemeral key, and for the PQ versions the ML-KEM frame,
     * into the message buffer before it reads the payload, so staging the
     * blocks any earlier makes writeMessage() encrypt its own key material as
     * the payload - a well-formed message whose blocks are garbage, with a tag
     * that still verifies.
     *
     * @param pqlen the PQ frame length from {@link SSU2Util#pqRequestExtra(int)}
     *              or {@link SSU2Util#pqCreatedExtra(int)}, 0 for version 2
     * @return the staging offset from the start of the long header
     */
    static int handshakePayloadOffset(int pqlen) {
        return LONG_HEADER_SIZE + KEY_LEN + pqlen;
    }

    /**
     * <p>The size a handshake packet's padding budget is measured against. Version
     * 4 needs the exact on-wire figure, because its ML-KEM frame already fills
     * the minimum MTU; the other versions have room to spare and are measured
     * against the payload blocks alone, as before the PQ work.
     *
     * @param version the negotiated SSU2 version
     * @param isIPv6 the address family of the packet
     * @param blockLen total length of the payload blocks written so far
     * @param pqlen the PQ frame length from {@link SSU2Util#pqRequestExtra(int)}
     *              or {@link SSU2Util#pqCreatedExtra(int)}, 0 for version 2
     * @return the size in bytes the padding budget is measured against
     */
    static int handshakePaddingBase(int version, boolean isIPv6, int blockLen, int pqlen) {
        return version == 4 ? handshakeWireSize(isIPv6, blockLen, pqlen) : blockLen;
    }

    /**
     * <p>The MTU a handshake packet's padding is sized against. Version 4 uses the
     * peer's MTU, because its frame alone exceeds {@link PeerState2#MIN_MTU};
     * the other versions are sized against the minimum, as before the PQ work.
     *
     * @param version the negotiated SSU2 version
     * @param mtu the peer's MTU in bytes
     * @return the MTU budget in bytes
     */
    static int handshakePaddingMTU(int version, int mtu) {
        return version == 4 ? mtu : PeerState2.MIN_MTU;
    }

    /**
     * <p>Adds the padding block a handshake packet can afford to the block list,
     * returning the new payload length. The budget comes from the version's own
     * geometry - see {@link #handshakePaddingBase(int, boolean, int, int)} and
     * {@link #handshakePaddingMTU(int, int)} - and running out of room is not
     * fatal, the packet simply goes out without padding.
     *
     * @param blocks the payload blocks staged so far, appended to if there is padding
     * @param len total length of those blocks
     * @param version the negotiated SSU2 version
     * @param isIPv6 the address family of the packet
     * @param pqlen the PQ frame length from {@link SSU2Util#pqRequestExtra(int)}
     *              or {@link SSU2Util#pqCreatedExtra(int)}, 0 for version 2
     * @param mtu the peer's MTU in bytes
     * @param maxPadding the house cap on the padding for this message type
     * @return the payload length, including the padding block if one was added
     */
    private int addHandshakePadding(List<Block> blocks, int len, int version,
                                    boolean isIPv6, int pqlen, int mtu, int maxPadding) {
        Block block = getPadding(handshakePaddingBase(version, isIPv6, len, pqlen),
                                 handshakePaddingMTU(version, mtu), maxPadding);
        if (block != null) {
            blocks.add(block);
            len += block.getTotalLength();
        }
        return len;
    }

    /**
     * <p>Encrypt and write out message 1 of the handshake, the SessionRequest.
     *
     * @param packet containing only 32 byte header
     * @param state the Noise handshake state, already started with our
     *              ephemeral key pair
     * @param isIPv6 the peer's address family, for the version 4 padding budget
     * @param mtu the peer's MTU, for the version 4 padding budget
     * @param hdrKey1 32-byte ChaCha20 key protecting header bytes 0-7
     * @param hdrKey2 32-byte ChaCha20 key protecting header bytes 8-31
     * @param needIntro append a relay tag request block, for a peer that asked
     *                  us to introduce it to a third peer
     * @param version the negotiated SSU2 version, 2 to 4
     * @param bob the peer's router hash, mixed into the handshake for the PQ
     *            versions, unused for version 2
     */
    private void encryptSessionRequest(UDPPacket packet, HandshakeState state, boolean isIPv6, int mtu,
                                       byte[] hdrKey1, byte[] hdrKey2, boolean needIntro,
                                       int version, Hash bob) {
        DatagramPacket pkt = packet.getPacket();
        byte[] data = pkt.getData();
        int off = pkt.getOffset();
        try {
            if (_log.shouldDebug())
                _log.debug("[SSU] After start: " + state);
            List<Block> blocks = new ArrayList<>(3);
            Block block = new SSU2Payload.DateTimeBlock(_context);
            int len = block.getTotalLength();
            blocks.add(block);
            if (needIntro) {
                block = new SSU2Payload.RelayTagRequestBlock();
                len += block.getTotalLength();
                blocks.add(block);
            }
            // The PQ frame goes on the wire ahead of the blocks, so it comes out
            // of the padding budget. Only version 4 is tight: header, key, frame
            // and MAC are already 1280 bytes, so a version 4 request needs an MTU
            // of MIN_MLKEM768_IPV4_MTU or MIN_MLKEM768_IPV6_MTU with no padding.
            int pqlen = pqRequestExtra(version);
            // No room for padding is not fatal, send the packet without it
            len = addHandshakePadding(blocks, len, version, isIPv6, pqlen, mtu,
                                      PADDING_MAX_SESSION_REQUEST);

            // If we skip past where the ephemeral key, and for the PQ versions
            // also the ML-KEM encapsulation key, will be, we can use the packet
            // for the plaintext and Noise will symmetric encrypt in-place. Any
            // earlier and writeMessage() encrypts its own key material as the
            // payload, with a valid tag over garbage.
            int payloadOff = off + handshakePayloadOffset(pqlen);
            SSU2Payload.writePayload(data, payloadOff, blocks);
            state.start();
            if (_log.shouldDebug())
                _log.debug("[SSU] State after start: " + state);
            // the PQ handshake hashes the peer's router hash, as i2pd does, and
            // the peer hashes their own, so both sides must, or the tags differ
            if (version != 2)
                state.mixHash(bob.getData(), 0, 32);
            state.mixHash(data, off, LONG_HEADER_SIZE);
            if (_log.shouldDebug())
                _log.debug("[SSU] Handshake hash after message 1: " + state);
            state.writeMessage(data, off + LONG_HEADER_SIZE, data, payloadOff, len);
            pkt.setLength(pkt.getLength() + KEY_LEN + pqlen + len + MAC_LEN);
        } catch (RuntimeException re) {
            if (_log.shouldWarn())
                _log.warn("[SSU] Building handshake message 1 failed -> Failing handshake" +
                          Log.errorWords(re));
            throw re;
        } catch (GeneralSecurityException gse) {
            if (_log.shouldWarn())
                _log.warn("[SSU] Building handshake message 1 failed -> Failing handshake" +
                          Log.errorWords(gse));
            throw new RuntimeException("Bad msg 1 out", gse);
        }
        if (_log.shouldDebug())
            _log.debug("[SSU] After message 1: " + state + "\n* " +
                       net.i2p.util.HexDump.dump(data, off, pkt.getLength()));
        SSU2Header.encryptHandshakeHeader(packet, hdrKey1, hdrKey2);
        if (_log.shouldDebug())
            _log.debug("[SSU] HandshakeHeader encrypted");
    }

    /**
     * <p>Encrypt and write out message 2 of the handshake, the SessionCreated.
     *
     * @param packet containing only 32 byte header
     * @param state the Noise handshake state, already started with our
     *              ephemeral key pair
     * @param mtu the peer's MTU, for the version 4 padding budget
     * @param hdrKey1 32-byte ChaCha20 key protecting header bytes 0-7
     * @param hdrKey2 32-byte ChaCha20 key protecting header bytes 8-31
     * @param relayTag relay tag for the peer to send us, or 0 to omit the relay
     *                 tag block
     * @param token may be null
     * @param ip the peer's address for the address block, 4 or 16 bytes
     * @param port the peer's UDP port for the address block
     * @param version the negotiated SSU2 version, 2 to 4
     */
    private void encryptSessionCreated(UDPPacket packet, HandshakeState state, int mtu,
                                       byte[] hdrKey1, byte[] hdrKey2, long relayTag,
                                       EstablishmentManager.Token token, byte[] ip, int port,
                                       int version) {
        DatagramPacket pkt = packet.getPacket();
        byte[] data = pkt.getData();
        int off = pkt.getOffset();
        try {
            List<Block> blocks = new ArrayList<>(4);
            Block block = new SSU2Payload.DateTimeBlock(_context);
            int len = block.getTotalLength();
            blocks.add(block);
            block = new SSU2Payload.AddressBlock(ip, port);
            len += block.getTotalLength();
            blocks.add(block);
            if (relayTag > 0) {
                block = new SSU2Payload.RelayTagBlock(relayTag);
                len += block.getTotalLength();
                blocks.add(block);
            }
            if (token != null) {
                block = new SSU2Payload.NewTokenBlock(token);
                len += block.getTotalLength();
                blocks.add(block);
            }
            // The PQ frame goes on the wire ahead of the blocks, so it comes out
            // of the padding budget. Only version 4 is tight, and less so than
            // the session request, because the ML-KEM ciphertext is smaller than
            // the encapsulation key.
            int pqlen = pqCreatedExtra(version);
            // No room for padding is not fatal, send the packet without it
            len = addHandshakePadding(blocks, len, version, ip.length == 16, pqlen, mtu,
                                      PADDING_MAX_SESSION_CREATED);

            // If we skip past where the ephemeral key, and for the PQ versions
            // also the ML-KEM ciphertext, will be, we can use the packet for the
            // plaintext and Noise will symmetric encrypt in-place. Any earlier
            // and writeMessage() encrypts its own key material as the payload,
            // with a valid tag over garbage.
            int payloadOff = off + handshakePayloadOffset(pqlen);
            SSU2Payload.writePayload(data, payloadOff, blocks);

            state.mixHash(data, off, LONG_HEADER_SIZE);
            if (_log.shouldDebug())
                _log.debug("[SSU] Handshake hash after message 2: " + state);
            state.writeMessage(data, off + LONG_HEADER_SIZE, data, payloadOff, len);
            pkt.setLength(pkt.getLength() + KEY_LEN + pqlen + len + MAC_LEN);
        } catch (RuntimeException re) {
            if (_log.shouldWarn())
                _log.warn("[SSU] Building handshake message 2 failed -> Failing handshake" +
                          Log.errorWords(re));
            throw re;
        } catch (GeneralSecurityException gse) {
            if (_log.shouldWarn())
                _log.warn("[SSU] Building handshake message 2 failed -> Failing handshake" +
                          Log.errorWords(gse));
            throw new RuntimeException("Bad msg 2 out", gse);
        }
        if (_log.shouldDebug())
            _log.debug("[SSU] After message 2: " + state);
        SSU2Header.encryptHandshakeHeader(packet, hdrKey1, hdrKey2);
    }

    /**
     * <p>Encrypt and write out the body of a Retry packet.
     *
     * @param packet containing only 32 byte header
     * @param chachaKey 32-byte ChaCha20-Poly1305 key for the payload, the
     *                  static introduction key
     * @param n packet number from the header, also the payload nonce
     * @param hdrKey1 32-byte ChaCha20 key protecting header bytes 0-7
     * @param hdrKey2 32-byte ChaCha20 key protecting header bytes 8-31
     * @param ip the peer's address for the address block, 4 or 16 bytes
     * @param port the peer's UDP port for the address block
     * @param terminationCode 0 normally, nonzero to send termination block
     */
    private void encryptRetry(UDPPacket packet, byte[] chachaKey, long n,
                              byte[] hdrKey1, byte[] hdrKey2, byte[] ip, int port,
                              int terminationCode) {
        Block block;
        if (terminationCode != 0) {
            block = new SSU2Payload.TerminationBlock(terminationCode, 0);
        } else {
            block = null;
        }
        encryptPeerTest(packet, chachaKey, n, hdrKey1, hdrKey2, ip, port, block);
    }

    /**
     * <p>Also used for hole punch with a relay request block.
     * Also used for retry with (usually) ptBlock = null.
     *
     * @param packet containing only 32 byte header
     * @param chachaKey 32-byte ChaCha20-Poly1305 key for the payload, the
     *                  static introduction key
     * @param n packet number from the header, also the payload nonce
     * @param hdrKey1 32-byte ChaCha20 key protecting header bytes 0-7
     * @param hdrKey2 32-byte ChaCha20 key protecting header bytes 8-31
     * @param ip the recipient's address for the address block, 4 or 16 bytes
     * @param port the recipient's UDP port for the address block
     * @param ptBlock Peer Test or Relay Request block. Null for retry.
     */
    private void encryptPeerTest(UDPPacket packet, byte[] chachaKey, long n,
                                 byte[] hdrKey1, byte[] hdrKey2, byte[] ip, int port,
                                 Block ptBlock) {
        DatagramPacket pkt = packet.getPacket();
        byte[] data = pkt.getData();
        int off = pkt.getOffset();
        try {
            List<Block> blocks = new ArrayList<>(4);
            Block block = new SSU2Payload.DateTimeBlock(_context);
            int len = block.getTotalLength();
            blocks.add(block);
            block = new SSU2Payload.AddressBlock(ip, port);
            len += block.getTotalLength();
            blocks.add(block);
            if (ptBlock != null) {
                len += ptBlock.getTotalLength();
                blocks.add(ptBlock);
            }
            // plenty of room
            block = getPadding(len, 1280);
            if (block == null) {return;}
            len += block.getTotalLength();
            blocks.add(block);
            SSU2Payload.writePayload(data, off + LONG_HEADER_SIZE, blocks);

            ChaChaPolyCipherState chacha = new ChaChaPolyCipherState();
            chacha.initializeKey(chachaKey, 0);
            chacha.setNonce(n);
            chacha.encryptWithAd(data, off, LONG_HEADER_SIZE,
                                 data, off + LONG_HEADER_SIZE, data, off + LONG_HEADER_SIZE, len);

            pkt.setLength(pkt.getLength() + len + MAC_LEN);
        } catch (RuntimeException re) {
            if (_log.shouldWarn())
                _log.warn("[SSU] Building retry, test or holepunch message failed -> Failing handshake" +
                          Log.errorWords(re));
            throw re;
        } catch (GeneralSecurityException gse) {
            if (_log.shouldWarn())
                _log.warn("[SSU] Building retry, test or holepunch message failed -> Failing handshake" +
                          Log.errorWords(gse));
            throw new RuntimeException("Bad retry/test/holepunch msg out", gse);
        }
        SSU2Header.encryptLongHeader(packet, hdrKey1, hdrKey2);
    }

    /**
     * <p>Encrypt and write out the body of a Token Request packet.
     *
     * @param packet containing only 32 byte header
     * @param chachaKey 32-byte ChaCha20-Poly1305 key for the payload, the
     *                  static introduction key
     * @param n packet number from the header, also the payload nonce
     * @param hdrKey1 32-byte ChaCha20 key protecting header bytes 0-7
     * @param hdrKey2 32-byte ChaCha20 key protecting header bytes 8-31
     */
    private void encryptTokenRequest(UDPPacket packet, byte[] chachaKey, long n,
                                     byte[] hdrKey1, byte[] hdrKey2) {
        DatagramPacket pkt = packet.getPacket();
        byte[] data = pkt.getData();
        int off = pkt.getOffset();
        try {
            List<Block> blocks = new ArrayList<>(2);
            Block block = new SSU2Payload.DateTimeBlock(_context);
            int len = block.getTotalLength();
            blocks.add(block);
            // plenty of room
            block = getPadding(len, 1280);
            if (block == null) {return;}
            len += block.getTotalLength();
            blocks.add(block);
            SSU2Payload.writePayload(data, off + LONG_HEADER_SIZE, blocks);

            ChaChaPolyCipherState chacha = new ChaChaPolyCipherState();
            chacha.initializeKey(chachaKey, 0);
            chacha.setNonce(n);
            chacha.encryptWithAd(data, off, LONG_HEADER_SIZE,
                                 data, off + LONG_HEADER_SIZE, data, off + LONG_HEADER_SIZE, len);

            pkt.setLength(pkt.getLength() + len + MAC_LEN);
        } catch (RuntimeException re) {
            if (_log.shouldWarn())
                _log.warn("[SSU] Building token request message failed -> Failing handshake" +
                          Log.errorWords(re));
            throw re;
        } catch (GeneralSecurityException gse) {
            if (_log.shouldWarn())
                _log.warn("[SSU] Building token request message failed -> Failing handshake" +
                          Log.errorWords(gse));
            throw new RuntimeException("BAD Token Request message out", gse);
        }
        SSU2Header.encryptLongHeader(packet, hdrKey1, hdrKey2);
    }

    /**
     * <p>If numFragments larger than 1, we do NOT encrypt the header here,
     * that's caller's responsibility.
     *
     * @param packet containing only 16 byte header
     * @param state the Noise handshake state, still open, that encrypts the
     *              payload in place
     * @param mtu peer's MTU in bytes, including the IP and UDP headers, which
     *            are subtracted here
     * @param numFragments total SessionConfirmed fragments, 1 - 15, written to
     *                     the header flags byte
     * @param addPadding force-add exactly this size a padding block, for jumbo only
     * @param isIPv6 true to subtract the 40-byte IPv6 header from the MTU,
     *               false for the 20-byte IPv4 header
     * @param hdrKey1 32-byte ChaCha20 key protecting header bytes 0-7
     * @param hdrKey2 32-byte ChaCha20 key protecting header bytes 8-15
     * @param riblock the RouterInfo block to send, already built
     * @param token may be null
     */
    private void encryptSessionConfirmed(UDPPacket packet, HandshakeState state, int mtu, int numFragments, int addPadding,
                                         boolean isIPv6, byte[] hdrKey1, byte[] hdrKey2,
                                         SSU2Payload.RIBlock riblock, EstablishmentManager.Token token) {
        DatagramPacket pkt = packet.getPacket();
        byte[] data = pkt.getData();
        int off = pkt.getOffset();
        data[off + SHORT_HEADER_FLAGS_OFFSET] = (byte) numFragments;  // fragment 0 of numFragments
        mtu -= UDP_HEADER_SIZE;
        mtu -= isIPv6 ? IPV6_HEADER_SIZE : IP_HEADER_SIZE;
        try {
            List<Block> blocks = new ArrayList<>(3);
            int len = riblock.getTotalLength();
            blocks.add(riblock);
            // only if room
            if (token != null && mtu - (SHORT_HEADER_SIZE + KEY_LEN + MAC_LEN + len + MAC_LEN) >= 15) {
                Block block = new SSU2Payload.NewTokenBlock(token);
                len += block.getTotalLength();
                blocks.add(block);
            }
            if (addPadding > 0) {
                // forced padding so last packet isn't too small
                Block block = new SSU2Payload.PaddingBlock(addPadding - 3);
                len += addPadding;
                blocks.add(block);
            } else {
                Block block = getPadding(len, mtu - (SHORT_HEADER_SIZE + KEY_LEN + MAC_LEN + MAC_LEN)); // 80
                if (block != null) {
                    len += block.getTotalLength();
                    blocks.add(block);
                }
            }

            // If we skip past where the static key and 1st MAC will be, we can
            // use the packet for the plaintext and Noise will symmetric encrypt in-place
            SSU2Payload.writePayload(data, off + SHORT_HEADER_SIZE + KEY_LEN + MAC_LEN, blocks);
            state.mixHash(data, off, SHORT_HEADER_SIZE);
            if (_log.shouldDebug())
                _log.debug("[SSU] Handshake hash after message 3: " + state);
            state.writeMessage(data, off + SHORT_HEADER_SIZE, data, off + SHORT_HEADER_SIZE + KEY_LEN + MAC_LEN, len);
            pkt.setLength(pkt.getLength() + KEY_LEN + MAC_LEN + len + MAC_LEN);
            if (_log.shouldDebug())
                _log.debug("[SSU] SessionConfirmed packet length is: " + pkt.getLength() + " bytes");
        } catch (RuntimeException re) {
            if (_log.shouldWarn())
                _log.warn("[SSU] Building handshake message 3 failed -> Failing handshake" +
                          Log.errorWords(re));
            throw re;
        } catch (GeneralSecurityException gse) {
            if (_log.shouldWarn())
                _log.warn("[SSU] Building handshake message 3 failed -> Failing handshake" +
                          Log.errorWords(gse));
            throw new RuntimeException("Bad msg 3 out", gse);
        }
        if (_log.shouldDebug())
            _log.debug("[SSU] After message 3: " + state);
        if (numFragments <= 1)
            SSU2Header.encryptShortHeader(packet, hdrKey1, hdrKey2);
    }

    /**
     * <p>Encrypts the payload of one data packet and appends the MAC.
     *
     * @param packet containing 16 byte header and all data with
     *               length set to the end of the data.
     *               This will extend the length by 16 for the MAC.
     * @param chacha the peer's send cipher state, locked for the duration of
     *               the encryption
     * @param n packet number from the header, also the payload nonce
     * @param hdrKey1 32-byte ChaCha20 key protecting header bytes 0-7
     * @param hdrKey2 32-byte ChaCha20 key protecting header bytes 8-15
     */
    private void encryptDataPacket(UDPPacket packet, CipherState chacha, long n,
                                    byte[] hdrKey1, byte[] hdrKey2) {
        DatagramPacket pkt = packet.getPacket();
        byte[] data = pkt.getData();
        int off = pkt.getOffset();
        int len = pkt.getLength();
        // Lock the per-peer cipher rather than cloning it. The clone cost five
        // objects per outbound data packet; the receive path already takes this
        // same lock (_rcvCha in PeerState2.receivePacket), and _sendCha is a leaf
        // lock held only across setNonce() plus one encryptWithAd(), so it cannot
        // participate in a cycle. Correctness is unaffected: the nonce is set
        // explicitly from the packet number on every call, and ChaCha20Poly
        // rebuilds the whole working state from (key, nonce) in setup().
        synchronized(chacha) {
            chacha.setNonce(n);
            try {
                chacha.encryptWithAd(data, off, SHORT_HEADER_SIZE,
                                     data, off + SHORT_HEADER_SIZE, data, off + SHORT_HEADER_SIZE, len - SHORT_HEADER_SIZE);
            } catch (GeneralSecurityException gse) {
                throw new IllegalArgumentException("Bad data msg", gse);
            }
        }
        len += MAC_LEN;
        pkt.setLength(len);
        if (len < MIN_DATA_LEN)
            // Throttled: this is an invariant of the builder above, so if it ever
            // breaks it breaks for every data packet we send, at packet rate
            _log.errorThrottled("ssu-short-packet",
                                "[SSU] Built data packet is shorter than the minimum -> Sending it anyway"
                                + "\n* Size: " + len + " bytes"
                                + "\n* Minimum: " + MIN_DATA_LEN + " bytes"
                                + "\n* Packet number: " + n);
        SSU2Header.encryptShortHeader(packet, hdrKey1, hdrKey2);
    }

    /**
     * <p>Random padding block up to the maximum size.
     *
     * @param len current length of the packet including IP/UDP header
     * (unless header subtracted from max)
     * If len == 0 ensure 8 byte block minimum
     * @param max max length of the packet
     * @return null if no room
     */
    private Block getPadding(int len, int max) {
        return getPadding(len, max, PADDING_MAX);
    }

    /**
     * <p>Random padding block with an explicit cap.
     *
     * @param len current length of the packet including IP/UDP header
     * (unless header subtracted from max)
     * If len == 0 ensure 8 byte block minimum
     * @param max max length of the packet
     * @param maxPadding max length of the padding (not including block header)
     * @return null if no room
     * @since 0.9.56
     */
    private Block getPadding(int len, int max, int maxPadding) {
        int padlen = paddingLength(len, max, maxPadding, _context.random());
        if (padlen < 0)
            return null;
        return new SSU2Payload.PaddingBlock(padlen);
    }

    /**
     * <p>The payload length of the padding block for a packet, or -1 when no
     * padding block fits.
     * <p>A packet with no payload of its own - a ping - gets a small bump to keep
     * the packet over the 40 byte minimum. The bump is inside the cap rather than
     * added after it: added after, a ping's padding ran past the cap, and past the
     * room left in the MTU, by the size of the bump.
     *
     * @param len current length of the packet including the IP/UDP header, or 0 for
     *            a packet with no payload of its own
     * @param max maximum length of the packet
     * @param maxPadding maximum length of the padding, not including the block header
     * @param rand the source the padding length is drawn from
     * @return the padding payload in bytes, or -1 if no padding block fits
     * @since 0.9.72+
     */
    static int paddingLength(int len, int max, int maxPadding, RandomSource rand) {
        int room = Math.min(max - len, maxPadding) - SSU2Payload.BLOCK_HEADER_SIZE;
        if (room < 0)
            return -1;
        // Only when there is room for the bump itself - the padding must never
        // exceed the room, whatever the cap or the MTU happens to be
        int bump = len == 0 && room >= PING_MIN_PACKET_BUMP ? PING_MIN_PACKET_BUMP : 0;
        int span = room - bump;
        return (span == 0 ? 0 : rand.nextInt(span + 1)) + bump;
    }

    /**
     * <p>Calculates the maximum payload size that can be sent to this peer in a single data packet.
     * @param peer the destination session, may be null
     * @return the max data size in bytes
     * @since 0.9.68+
     */
    public static int getMaxDataSize(PeerState peer) {
        if (peer == null) {return 0;}
        return peer.getMTU() - dataPacketOverhead(peer.isIPv6());
    }

}
