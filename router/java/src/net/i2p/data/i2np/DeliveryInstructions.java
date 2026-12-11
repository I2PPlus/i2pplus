package net.i2p.data.i2np;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.InputStream;
import java.io.OutputStream;
import net.i2p.data.DataHelper;
import net.i2p.data.DataStructureImpl;
import net.i2p.data.Hash;
import net.i2p.data.SessionKey;
import net.i2p.data.TunnelId;

/**
 * <p>Contains the delivery instructions for garlic cloves.
 * Generic "delivery instructions" are used both in tunnel messages and in
 * garlic cloves, with slight differences. However, the tunnel message generator
 * TrivialPreprocessor and reader FragmentHandler do not use this class,
 * the reading and writing is handled inline there.
 *
 */
public class DeliveryInstructions extends DataStructureImpl {
    /** <p>0-3, set by delivery mode constants. */
    private int _deliveryMode;
    /**
     * <p>Delivery mode keeping the message on this router.
     */
    public final static int DELIVERY_MODE_LOCAL = 0;
    /**
     * <p>Delivery mode sending the message to a destination's client.
     */
    public final static int DELIVERY_MODE_DESTINATION = 1;
    /**
     * <p>Delivery mode sending the message to a router's transport.
     */
    public final static int DELIVERY_MODE_ROUTER = 2;
    /**
     * <p>Delivery mode sending the message into a named tunnel.
     */
    public final static int DELIVERY_MODE_TUNNEL = 3;
    /** <p>Hash of the destination for DESTINATION mode. */
    private Hash _destinationHash;
    /** <p>Hash of the router for ROUTER or TUNNEL mode. */
    private Hash _routerHash;
    /** <p>Tunnel ID for TUNNEL mode. */
    private TunnelId _tunnelId;
    /** <p>Whether a delivery delay was requested. */
    private boolean _delayRequested;
    /** <p>Delay duration in seconds (obsolete, not implemented). */
    private long _delaySeconds;

    /** <p>Flag bit pattern for local delivery mode. */
    private final static int FLAG_MODE_LOCAL = 0;
    /** <p>Flag bit pattern for destination delivery mode. */
    private final static int FLAG_MODE_DESTINATION = 1;
    /** <p>Flag bit pattern for router delivery mode. */
    private final static int FLAG_MODE_ROUTER = 2;
    /** <p>Flag bit pattern for tunnel delivery mode. */
    private final static int FLAG_MODE_TUNNEL = 3;

    /** <p>Bitmask isolating the mode field in the flag byte. */
    private final static int FLAG_MODE = 96;
    /** <p>Bitmask for the delay-requested flag. */
    private final static int FLAG_DELAY = 16;

    /**
     * <p>Immutable local instructions, no options.
     *
     * @since 0.9.9
     */
    public static final DeliveryInstructions LOCAL = new LocalInstructions();

    /**
     * <p>Returns immutable local instructions, or new.
     *
     * @param data the buffer holding the encoded delivery instructions
     * @param offset the index within data of the flags byte starting the instructions
     * @return the shared LOCAL instance when the flags byte is zero, otherwise a newly parsed instance
     * @since 0.9.20
     */
    public static DeliveryInstructions create(byte[] data, int offset) {
        if (data[offset] == 0)
            return LOCAL;
        DeliveryInstructions rv = new DeliveryInstructions();
        rv.readBytes(data, offset);
        return rv;
    }

    /**
     * <p>Creates instructions with an unset delivery mode of -1.
     */
    public DeliveryInstructions() {
        _deliveryMode = -1;
    }

    /**
     * <p>For cloves only (not tunnels), default null
     * Unused — always returns null, feature not implemented.
     * @return the encryption key
     */
    public SessionKey getEncryptionKey() { return /* _encryptionKey */ null; }

    /**
     * <p>Default -1.
     *
     * @return the delivery mode, 0 through 3, or -1 when no mode has been set
     */
    public int getDeliveryMode() { return _deliveryMode; }

    /**
     * <p>Delivery mode of the message.
     *
     * @param mode 0-3
     */
    public void setDeliveryMode(int mode) { _deliveryMode = mode; }

    /**
     * <p>Default null.
     *
     * @return the destination hash, or null unless the mode is DESTINATION
     */
    public Hash getDestination() { return _destinationHash; }

    /**
     * <p>Required for DESTINATION.
     *
     * @param dest the destination to deliver to
     */
    public void setDestination(Hash dest) { _destinationHash = dest; }

    /**
     * <p>Default null.
     *
     * @return the router hash, or null unless the mode is ROUTER or TUNNEL
     */
    public Hash getRouter() { return _routerHash; }

    /**
     * <p>Required for ROUTER or TUNNEL.
     *
     * @param router the router to deliver to
     */
    public void setRouter(Hash router) { _routerHash = router; }

    /**
     * <p>Default null.
     *
     * @return the tunnel to deliver to, or null unless the mode is TUNNEL
     */
    public TunnelId getTunnelId() { return _tunnelId; }

    /**
     * <p>Required for TUNNEL.
     *
     * @param id the tunnel to deliver to
     */
    public void setTunnelId(TunnelId id) { _tunnelId = id; }

    /**
     * <p>Defaults to false.
     * Obsolete — delay not implemented in this release.
     * @return the delay requested
     */
    public boolean getDelayRequested() { return _delayRequested; }

    /**
     * <p>Defaults to false.
     * Obsolete — delay not implemented in this release.
     *
     * @param req true to request delayed delivery; the request is stored but never acted on
     */
    public void setDelayRequested(boolean req) { _delayRequested = req; }

    /**
     * <p>Defaults to 0.
     * Obsolete — delay not implemented in this release.
     * @return the delay seconds
     */
    public long getDelaySeconds() { return _delaySeconds; }

    /**
     * <p>Defaults to 0.
     * Obsolete — delay not implemented in this release.
     *
     * @param seconds the delay to request, in seconds; stored but never acted on
     */
    public void setDelaySeconds(long seconds) { _delaySeconds = seconds; }

    /**
     * <p>Not supported, use readBytes(byte[], int).
     * @throws UnsupportedOperationException always; the stream form is not implemented
     */
    public void readBytes(InputStream in) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Populate the delivery instructions from the byte array, starting at the given offset.
     *
     * @param data the buffer holding the encoded delivery instructions
     * @param offset the index within data of the flags byte starting the instructions
     * @return the number of bytes read
     */
    public int readBytes(byte[] data, int offset) {
        int cur = offset;
        int flags = data[cur] & 0xff;
        cur++;

        setDeliveryMode(flagMode(flags));
        switch (flagMode(flags)) {
            case FLAG_MODE_LOCAL:
                break;
            case FLAG_MODE_DESTINATION:
                //byte[] destHash = new byte[Hash.HASH_LENGTH];
                //System.arraycopy(data, cur, destHash, 0, Hash.HASH_LENGTH);
                Hash dh = Hash.create(data, cur);
                cur += Hash.HASH_LENGTH;
                setDestination(dh);
                break;
            case FLAG_MODE_ROUTER:
                //byte[] routerHash = new byte[Hash.HASH_LENGTH];
                //System.arraycopy(data, cur, routerHash, 0, Hash.HASH_LENGTH);
                Hash rh = Hash.create(data, cur);
                cur += Hash.HASH_LENGTH;
                setRouter(rh);
                break;
            case FLAG_MODE_TUNNEL:
                //byte[] tunnelRouterHash = new byte[Hash.HASH_LENGTH];
                //System.arraycopy(data, cur, tunnelRouterHash, 0, Hash.HASH_LENGTH);
                Hash trh = Hash.create(data, cur);
                cur += Hash.HASH_LENGTH;
                setRouter(trh);
                setTunnelId(new TunnelId(DataHelper.fromLong(data, cur, 4)));
                cur += 4;
                break;
        }

        if (flagDelay(flags)) {
            long delay = DataHelper.fromLong(data, cur, 4);
            cur += 4;
            setDelayRequested(true);
            setDelaySeconds(delay);
        } else {
            setDelayRequested(false);
        }
        return cur - offset;
    }

    /**
     * <p>Extract the delivery mode from the flags byte.
     *
     * @param flags the raw flags byte from the wire
     * @return the delivery mode, 0-3, held in the two high bits
     */
    private static int flagMode(int flags) {
        int v = flags & FLAG_MODE;
        v >>>= 5;
        return v;
    }

    /**
     * <p>Whether the delay flag is set in the flags byte.
     *
     * @param flags the raw flags byte from the wire
     * @return true if the delay bit is set
     */
    private static boolean flagDelay(int flags) {
        return (0 != (flags & FLAG_DELAY));
    }

    /**
     * <p>Encodes the current delivery mode and delay into flag byte.
     *
     * @return the flags byte: the delivery mode in the two high bits, plus the
     *         delay bit set if a delay was requested
     */
    private int getFlags() {
        int val = 0;

        switch (getDeliveryMode()) {
            case FLAG_MODE_LOCAL:
                break;
            case FLAG_MODE_DESTINATION:
                val = FLAG_MODE_DESTINATION << 5;
                break;
            case FLAG_MODE_ROUTER:
                val = FLAG_MODE_ROUTER << 5;
                break;
            case FLAG_MODE_TUNNEL:
                val = FLAG_MODE_TUNNEL << 5;
                break;
        }
        if (getDelayRequested())
            val |= FLAG_DELAY;
        return val;
    }

    /**
     * <p>Size of the serialized additional delivery info in bytes.
     *
     * @return the total size of the destination or router hash, tunnel ID and
     *         delay fields required by the current delivery mode
     */
    private int getAdditionalInfoSize() {
        int additionalSize = 0;

        switch (getDeliveryMode()) {
            case FLAG_MODE_LOCAL:
                break;
            case FLAG_MODE_DESTINATION:
                if (_destinationHash == null) throw new IllegalStateException("Destination hash is not set");
                additionalSize += Hash.HASH_LENGTH;
                break;
            case FLAG_MODE_ROUTER:
                if (_routerHash == null) throw new IllegalStateException("Router hash is not set");
                additionalSize += Hash.HASH_LENGTH;
                break;
            case FLAG_MODE_TUNNEL:
                if ( (_routerHash == null) || (_tunnelId == null) ) throw new IllegalStateException("Router hash or tunnel ID is not set");
                additionalSize += Hash.HASH_LENGTH;
                additionalSize += 4; // tunnelId
                break;
        }

        if (getDelayRequested()) {
            additionalSize += 4;
        }
        return additionalSize;
    }

    /**
     * <p>Serializes additional delivery info (hash, tunnel ID, delay) into buffer.
     *
     * @param rv the buffer to write into, large enough for the current mode
     * @param offset where in the buffer to start writing
     * @return the number of bytes written
     */
    private int getAdditionalInfo(byte[] rv, int offset) {
        int origOffset = offset;

        switch (getDeliveryMode()) {
            case FLAG_MODE_LOCAL:
                break;
            case FLAG_MODE_DESTINATION:
                if (_destinationHash == null) throw new IllegalStateException("Destination hash is not set");
                System.arraycopy(_destinationHash.getData(), 0, rv, offset, Hash.HASH_LENGTH);
                offset += Hash.HASH_LENGTH;
                break;
            case FLAG_MODE_ROUTER:
                if (_routerHash == null) throw new IllegalStateException("Router hash is not set");
                System.arraycopy(_routerHash.getData(), 0, rv, offset, Hash.HASH_LENGTH);
                offset += Hash.HASH_LENGTH;
                break;
            case FLAG_MODE_TUNNEL:
                if ( (_routerHash == null) || (_tunnelId == null) ) throw new IllegalStateException("Router hash or tunnel ID is not set");
                System.arraycopy(_routerHash.getData(), 0, rv, offset, Hash.HASH_LENGTH);
                offset += Hash.HASH_LENGTH;
                DataHelper.toLong(rv, offset, 4, _tunnelId.getTunnelId());
                offset += 4;
                break;
        }
        if (getDelayRequested()) {
            DataHelper.toLong(rv, offset, 4, getDelaySeconds());
            offset += 4;
        }
        return offset - origOffset;
    }

    /**
     * <p>Not supported, use writeBytes(byte[], int).
     * @throws UnsupportedOperationException always; the stream form is not implemented
     */
    public void writeBytes(OutputStream out) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Serialize the delivery instructions into the byte array, starting at the given offset.
     *
     * @param target the buffer to serialize into
     * @param offset the index within target of the first byte written
     * @return the number of bytes written to the target
     */
    public int writeBytes(byte[] target, int offset) {
        if ( (_deliveryMode < 0) || (_deliveryMode > FLAG_MODE_TUNNEL) ) throw new IllegalStateException("Invalid data: mode = " + _deliveryMode);
        int flags = getFlags();
        int origOffset = offset;
        target[offset++] = (byte) flags;
        offset += getAdditionalInfo(target, offset);
        return offset - origOffset;
    }

    /**
     * <p>Size of the serialized delivery instructions in bytes.
     * @return the flags byte plus any mode-specific fields
     */
    public int getSize() {
        return 1 + getAdditionalInfoSize(); // flags +
    }

    /**
     * <p>Compare the delivery instructions for equality, including mode, delay, and target fields.
     */
    @Override
    public boolean equals(Object obj) {
        if ((obj == null) || !(obj instanceof DeliveryInstructions)) {return false;}
        DeliveryInstructions instr = (DeliveryInstructions)obj;
        return (getDelayRequested() == instr.getDelayRequested()) &&
               (getDelaySeconds() == instr.getDelaySeconds()) &&
               (getDeliveryMode() == instr.getDeliveryMode()) &&
               //(getEncrypted() == instr.getEncrypted()) &&
               DataHelper.eq(getDestination(), instr.getDestination()) &&
               DataHelper.eq(getEncryptionKey(), instr.getEncryptionKey()) &&
               DataHelper.eq(getRouter(), instr.getRouter()) &&
               DataHelper.eq(getTunnelId(), instr.getTunnelId());
    }

    /**
     * <p>Hash code combining the delay, mode, and target fields.
     * @return the hash code
     */
    @Override
    public int hashCode() {
        return (int)getDelaySeconds() +
                    getDeliveryMode() +
                    DataHelper.hashCode(getDestination()) +
                    DataHelper.hashCode(getEncryptionKey()) +
                    DataHelper.hashCode(getRouter()) +
                    DataHelper.hashCode(getTunnelId());
    }

    /**
     * <p>String form for debugging, showing the mode and any delay or target fields.
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(128);
        buf.append("\n* Delivery mode: ");
        switch (getDeliveryMode()) {
            case DELIVERY_MODE_LOCAL:
                buf.append("Local");
                break;
            case DELIVERY_MODE_DESTINATION:
                break;
            case DELIVERY_MODE_ROUTER:
                buf.append("Router");
                break;
            case DELIVERY_MODE_TUNNEL:
                buf.append("Tunnel");
                break;
        }
        if (_delayRequested) {buf.append("\n* Delay seconds: ").append(getDelaySeconds());}
        if (_destinationHash != null) {buf.append("\n* Destination: ").append(getDestination());}
        if (_tunnelId != null) {buf.append("\n* TunnelId: ").append(getTunnelId());}
        if (_routerHash != null) {buf.append("\n* Router: ").append(getRouter());}
        return buf.toString();
    }

    /**
     * <p>An immutable local delivery instructions with no options
     * for efficiency.
     *
     * @since 0.9.9
     */
    private static final class LocalInstructions extends DeliveryInstructions {
        /**
         * <p>Local delivery with no options, the mode fixed to LOCAL.
         */
        private LocalInstructions() {}

        /**
         * <p>Delivery mode for this local delivery.
         * @return the delivery mode
         */
        @Override
        public int getDeliveryMode() { return DELIVERY_MODE_LOCAL; }

        /**
         * <p>Throws, as local delivery instructions are immutable.
         */
        @Override
        public void setDeliveryMode(int mode) {
            throw new RuntimeException("immutable");
        }

        /**
         * <p>Throws, as local delivery instructions are immutable.
         */
        @Override
        public void setDestination(Hash dest) {
            throw new RuntimeException("immutable");
        }

        /**
         * <p>Throws, as local delivery instructions are immutable.
         */
        @Override
        public void setRouter(Hash router) {
            throw new RuntimeException("immutable");
        }

        /**
         * <p>Throws, as local delivery instructions are immutable.
         */
        @Override
        public void setTunnelId(TunnelId id) {
            throw new RuntimeException("immutable");
        }

        /**
         * <p>Throws, as local delivery instructions are immutable.
         */
        @Override
        public void setDelayRequested(boolean req) {
            throw new RuntimeException("immutable");
        }

        /**
         * <p>Throws, as local delivery instructions are immutable.
         */
        @Override
        public void setDelaySeconds(long seconds) {
            throw new RuntimeException("immutable");
        }

        /**
         * <p>Throws, as local delivery instructions are immutable.
         */
        @Override
        public int readBytes(byte[] data, int offset) {
            throw new RuntimeException("immutable");
        }

        /**
         * <p>Writes the zero flag byte, as local delivery has no additional info.
         */
        @Override
        public int writeBytes(byte[] target, int offset) {
            target[offset] = 0;
            return 1;
        }

        /**
         * <p>Local delivery serializes to a single flag byte.
         * @return always 1
         */
        @Override
        public int getSize() {
            return 1;
        }

        /**
         * <p>String form for debugging.
         */
        @Override
        public String toString() {
            return "\n\tDelivery Instructions:" +
                    "\n* Delivery mode: local";
        }
    }
}
