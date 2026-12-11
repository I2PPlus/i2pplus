package net.i2p.router.transport.udp;

import net.i2p.data.DataFormatException;

/**
 * <p>A payload block that is wrong on its face, before anything is done with it: an
 * ADDRESS block whose value cannot be a destination, or an OPTIONS block carrying
 * less than the 12 bytes of options the specification requires.
 *
 * <p>It extends {@link DataFormatException} so every caller that already catches
 * that keeps working unchanged, and it exists because the catch site has to know
 * what happened without reading prose. A block fault is the peer's doing, and the
 * site that parses the packet charges the peer for it;
 * {@link EstablishFaultException} is the opposite case, a fault in the state we
 * hold for the peer, which must not be charged to anyone. Telling the two apart by
 * the message alone means matching prose that the next log sweep rewords, so the
 * reason travels as an enum member.
 *
 * @since 0.9.72+
 */
class PayloadFaultException extends DataFormatException {

    /** <p>Serial version UID for this serializable class. */
    private static final long serialVersionUID = 1L;

    /**
     * <p>What is wrong with the block. Each member carries the words the log shows,
     * so the finding does not depend on the reader knowing block type numbers.
     */
    enum Fault {

        /** <p>An ADDRESS block whose IP is all zeros, 0.0.0.0 or the IPv6 equivalent. */
        ZERO_ADDRESS("Address block is all zeros"),

        /** <p>An ADDRESS block with no port to send to. */
        NO_PORT("Address block has no port"),

        /** <p>An OPTIONS block carrying less than the 12 bytes the spec requires. */
        SHORT_OPTIONS("Options block is shorter than 12 bytes");

        /** <p>The words this fault is logged with. */
        private final String _words;

        /**
         * <p>Name the fault and give it the words to be read.
         *
         * @param words the finding as the log shows it
         */
        Fault(String words) {
            _words = words;
        }

        /**
         * <p>The finding in words, for the log line and for a test to pin.
         *
         * @return the words, never null or empty
         */
        String words() {
            return _words;
        }
    }

    /** <p>What is wrong with the block. */
    private final Fault _fault;

    /**
     * <p>Carry one block fault, with the words the log shows for it.
     *
     * @param fault what is wrong with the block; the message is its words
     */
    PayloadFaultException(Fault fault) {
        // No stack trace of our own: a peer buys one of these per packet, and the
        // frames are our own receive path - the same reasoning as RIException.
        super(fault.words(), null, false);
        _fault = fault;
    }

    /**
     * <p>What is wrong with the block.
     *
     * @return the fault, never null
     */
    Fault getFault() {
        return _fault;
    }
}
