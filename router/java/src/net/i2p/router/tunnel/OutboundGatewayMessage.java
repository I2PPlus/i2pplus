package net.i2p.router.tunnel;

import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.*;
import net.i2p.router.util.CDPQEntry;

/**
 * <p>Stores all the state for an unsent or partially-sent message.
 *
 * @since 0.9.3
 */
class OutboundGatewayMessage extends PendingGatewayMessage implements CDPQEntry {
    /** <p>Sequence number in the tunnel's CDP window. */
    private long _seqNum;
    /** <p>Priority level the message was sent at. */
    private final int _priority;

    /**
     * <p>Caches the message priority, which the fragmenter queue orders by.
     *
     * @param message the I2NP message to be delivered, whose priority is cached here
     * @param toRouter the router the message is addressed to
     * @param toTunnel the tunnel the message is addressed to
     */
    public OutboundGatewayMessage(I2NPMessage message, Hash toRouter, TunnelId toTunnel) {
        super(message, toRouter, toTunnel);
        _priority = getPriority(message);
    }

    /**
     * <p>For CDPQ.
     */
    @Override
    public void setSeqNum(long num) {
        _seqNum = num;
    }

    /**
     * <p>For CDPQ.
     * @return the seq num
     */
    public long getSeqNum() {
        return _seqNum;
    }

    /**
     * <p>For CDPQ.
     * @return the CDPQ priority assigned at construction
     */
    public int getPriority() {
        return _priority;
    }

    /**
     * <p>This is just for priority in the queue waiting for the fragmenter.
     * After the fragmenter, they will be OutNetMessages with priority 400.
     * We use the same 100-500 priority as OutNetMessage so the stats
     * in CoDelPriorityBlockingQueue work.
     * <p>
     * We could - perhaps - have BatchedPreprocessor pass the max priority of
     * any message fragment in a TunnelDataMessage to the OutboundReceiver, to
     * set the OutNetMessage priority - but that may just make more of an
     * out-of-order mess and failed reconstruction of fragments.
     *
     * @param message the message to classify, its type selects the priority
     * @return the CDPQ priority for the message type, 1000 for a tagset
     *         reply down to 100 for regular data and anything unexpected
     */
    private static int getPriority(I2NPMessage message) {
        switch (message.getType()) {

            // tagset/LS reply
            case DeliveryStatusMessage.MESSAGE_TYPE:
                return 1000;

            // building new IB tunnel
            case ShortTunnelBuildMessage.MESSAGE_TYPE:
            case TunnelBuildMessage.MESSAGE_TYPE:
            case VariableTunnelBuildMessage.MESSAGE_TYPE:
                return 500;

            // LS store
            case DatabaseStoreMessage.MESSAGE_TYPE:
                return 400;

            // LS verify
            case DatabaseLookupMessage.MESSAGE_TYPE:
                return 300;

            // regular data
            case GarlicMessage.MESSAGE_TYPE:
                return 200;

            // these shouldn't go into a OBGW
            case DatabaseSearchReplyMessage.MESSAGE_TYPE:
            case DataMessage.MESSAGE_TYPE:
            case OutboundTunnelBuildReplyMessage.MESSAGE_TYPE:
            case TunnelBuildReplyMessage.MESSAGE_TYPE:
            case TunnelDataMessage.MESSAGE_TYPE:
            case TunnelGatewayMessage.MESSAGE_TYPE:
            case VariableTunnelBuildReplyMessage.MESSAGE_TYPE:
            default:
                return 100;

        }
    }
}
