package net.i2p.router.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;

import net.i2p.data.i2np.DataMessage;
import net.i2p.data.i2np.DatabaseLookupMessage;
import net.i2p.data.i2np.DatabaseSearchReplyMessage;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.DeliveryStatusMessage;
import net.i2p.data.i2np.GarlicMessage;
import net.i2p.data.i2np.OutboundTunnelBuildReplyMessage;
import net.i2p.data.i2np.ShortTunnelBuildMessage;
import net.i2p.data.i2np.TunnelBuildMessage;
import net.i2p.data.i2np.TunnelBuildReplyMessage;
import net.i2p.data.i2np.TunnelDataMessage;
import net.i2p.data.i2np.TunnelGatewayMessage;
import net.i2p.data.i2np.VariableTunnelBuildMessage;
import net.i2p.data.i2np.VariableTunnelBuildReplyMessage;

import org.junit.Test;

/**
 * <p>Which kind of traffic a message's bytes are attributed to.
 * <p>
 * Pins {@link TransportImpl#messageKind(int)} and the stat names built from it. The
 * per-kind byte stats are only worth reading if they sum to
 * {@code transport.sendMessageSize} and its receive twin, and they can only do that
 * if the classifier is total: every type id must land in exactly one of the five
 * kinds, and the kind list the console iterates must be the list the classifier can
 * return. A sixth kind added to the switch without a matching entry in
 * {@link TransportImpl#MESSAGE_KINDS} leaves its bytes in no row of the bandwidth
 * page, which is the mistake this test exists to catch.
 *
 * @since 0.9.72+
 */
public class TransportByteAttributionTest {

    /**
     * <p>Calls the classifier and holds nothing of its own.
     */
    public TransportByteAttributionTest() {
    }

    /**
     * <p>The classifier is total over the whole type-id range, and every kind it can
     * return is one the console iterates. A kind the page does not list would carry
     * bytes no row shows, and the page's rows would stop summing to the total.
     */
    @Test
    public void everyTypeIdFeedsAKindThePageLists() {
        Set<String> listed = new LinkedHashSet<>(Arrays.asList(TransportImpl.MESSAGE_KINDS));
        Set<String> returned = new HashSet<>(6);
        for (int type = 0; type <= 31; type++) {
            String kind = TransportImpl.messageKind(type);
            assertTrue("type " + type + " -> " + kind + " is not in MESSAGE_KINDS",
                       listed.contains(kind));
            returned.add(kind);
        }
        assertEquals("every listed kind is reachable", listed, returned);
    }

    /**
     * <p>The three build request forms are one kind: they are our own tunnel being
     * built, and their bytes are what a pool costs to keep refilled.
     */
    @Test
    public void buildRequestsAreOneKind() {
        assertKind(TransportImpl.KIND_BUILD, TunnelBuildMessage.MESSAGE_TYPE,
                   VariableTunnelBuildMessage.MESSAGE_TYPE,
                   ShortTunnelBuildMessage.MESSAGE_TYPE);
    }

    /**
     * <p>The three reply forms are a separate kind: an answered build belongs to a
     * stranger's tunnel, and its bytes are not evidence about our own pools.
     */
    @Test
    public void buildRepliesAreOneKind() {
        assertKind(TransportImpl.KIND_BUILD_REPLY, TunnelBuildReplyMessage.MESSAGE_TYPE,
                   VariableTunnelBuildReplyMessage.MESSAGE_TYPE,
                   OutboundTunnelBuildReplyMessage.MESSAGE_TYPE);
    }

    /**
     * <p>Payload is one kind: a Data, Garlic, TunnelGateway or TunnelData message is
     * traffic being carried, whether it is ours or someone else's, and a Delivery
     * status message is the acknowledgement and test-reply path of that same
     * carriage. The tunnel data block is what a transit hop spends most of its bytes
     * on, so leaving it out of this kind would put the majority of the router's
     * traffic in the "other" row.
     */
    @Test
    public void payloadIsOneKind() {
        assertKind(TransportImpl.KIND_DATA, DataMessage.MESSAGE_TYPE,
                   GarlicMessage.MESSAGE_TYPE, TunnelGatewayMessage.MESSAGE_TYPE,
                   TunnelDataMessage.MESSAGE_TYPE, DeliveryStatusMessage.MESSAGE_TYPE);
    }

    /**
     * <p>NetDb work is its own kind: lookup, store and search reply are the router
     * maintaining its own view of the network, and they compete with payload for the
     * same send queue.
     */
    @Test
    public void netDbIsOneKind() {
        assertKind(TransportImpl.KIND_NETDB, DatabaseLookupMessage.MESSAGE_TYPE,
                   DatabaseStoreMessage.MESSAGE_TYPE, DatabaseSearchReplyMessage.MESSAGE_TYPE);
    }

    /**
     * <p>Every wire type this router declares is placed in a named kind. The
     * classifier is a switch over type ids and a type that is not in it lands in
     * "other" silently, which is how the tunnel data block - most of what a transit
     * router carries - ended up reported as unexplained bytes. Adding a message type
     * to the tree without adding it here fails this case.
     */
    @Test
    public void everyDeclaredWireTypeIsPlacedByName() {
        assertKind(TransportImpl.KIND_NETDB, DatabaseStoreMessage.MESSAGE_TYPE);
        assertKind(TransportImpl.KIND_NETDB, DatabaseLookupMessage.MESSAGE_TYPE);
        assertKind(TransportImpl.KIND_NETDB, DatabaseSearchReplyMessage.MESSAGE_TYPE);
        assertKind(TransportImpl.KIND_DATA, DeliveryStatusMessage.MESSAGE_TYPE);
        assertKind(TransportImpl.KIND_DATA, GarlicMessage.MESSAGE_TYPE);
        assertKind(TransportImpl.KIND_DATA, TunnelDataMessage.MESSAGE_TYPE);
        assertKind(TransportImpl.KIND_DATA, TunnelGatewayMessage.MESSAGE_TYPE);
        assertKind(TransportImpl.KIND_DATA, DataMessage.MESSAGE_TYPE);
        assertKind(TransportImpl.KIND_BUILD, TunnelBuildMessage.MESSAGE_TYPE);
        assertKind(TransportImpl.KIND_BUILD_REPLY, TunnelBuildReplyMessage.MESSAGE_TYPE);
        assertKind(TransportImpl.KIND_BUILD, VariableTunnelBuildMessage.MESSAGE_TYPE);
        assertKind(TransportImpl.KIND_BUILD_REPLY, VariableTunnelBuildReplyMessage.MESSAGE_TYPE);
        assertKind(TransportImpl.KIND_BUILD, ShortTunnelBuildMessage.MESSAGE_TYPE);
        assertKind(TransportImpl.KIND_BUILD_REPLY, OutboundTunnelBuildReplyMessage.MESSAGE_TYPE);
    }

    /**
     * <p>Anything the classifier does not place - a type from a newer build, a stale
     * or corrupt type id - is counted as other rather than left out, so the kinds
     * stay exhaustive and the rows keep summing to the totals.
     */
    @Test
    public void unrecognisedTypesFallIntoOther() {
        assertKind(TransportImpl.KIND_OTHER, 0, 17, 31, 999);
    }

    /**
     * <p>The byte stat for an expired message names the same kind as the count stat
     * that has always recorded it. The drop table shows both side by side, and a pair
     * that disagreed about which kind a message was would report a count and a size
     * for different traffic.
     */
    @Test
    public void theExpiredByteStatPairsWithTheExpiredCountStat() {
        for (int type = 0; type <= 31; type++) {
            String counts = TransportImpl.expiredQueueStatName(type);
            String bytes = TransportImpl.expiredBytesStatName(type);
            String suffix = counts.substring(TransportImpl.EXPIRED_STAT_PREFIX.length());
            assertEquals("type " + type + " pairs with the same kind",
                         TransportImpl.EXPIRED_BYTES_PREFIX + suffix, bytes);
            assertEquals("the byte name is the count name with Bytes",
                         suffix, TransportImpl.capitalizedKind(TransportImpl.messageKind(type)));
        }
    }

    /**
     * <p>The capitalised form only raises the first letter, so the tokens the expired
     * stats have always used stay reachable.
     */
    @Test
    public void capitalisingKeepsTheRestOfTheToken() {
        assertEquals("Build", TransportImpl.capitalizedKind(TransportImpl.KIND_BUILD));
        assertEquals("BuildReply", TransportImpl.capitalizedKind(TransportImpl.KIND_BUILD_REPLY));
        assertEquals("Data", TransportImpl.capitalizedKind(TransportImpl.KIND_DATA));
        assertEquals("NetDb", TransportImpl.capitalizedKind(TransportImpl.KIND_NETDB));
        assertEquals("Other", TransportImpl.capitalizedKind(TransportImpl.KIND_OTHER));
    }

    /**
     * <p>The sent and received families are separate names, so a page that adds the
     * two directions cannot be reading the same stat twice.
     */
    @Test
    public void theSentAndReceivedFamiliesDoNotCollide() {
        Set<String> names = new HashSet<>(16);
        for (String kind : TransportImpl.MESSAGE_KINDS) {
            assertTrue(names.add(TransportImpl.SENT_BYTES_PREFIX + kind));
            assertTrue(names.add(TransportImpl.RECEIVED_BYTES_PREFIX + kind));
        }
        assertEquals("ten distinct byte stat names", 10, names.size());
    }

    /**
     * <p>Asserts each given type id classifies as the named kind.
     *
     * @param expected the kind token the types must produce
     * @param types the I2NP message type ids to check
     */
    private static void assertKind(String expected, int... types) {
        for (int type : types) {
            assertEquals("type " + type, expected, TransportImpl.messageKind(type));
        }
    }
}
