package net.i2p.router.transport.udp;

/**
 * <p>Generic means of SACK/NACK transmission for partially or fully
 * received messages.
 */
interface ACKBitfield {

    /**
     * <p>The message ID this is partially ACKing.
     *
     * @return the 32 bit message ID from the session's outbound sequence
     */
    public long getMessageId();

    /**
     * <p>The number of fragments covered in this bitfield.
     *
     * @return number of fragments
     */
    public int fragmentCount();

    /**
     * <p>Check if the given fragment has been received.
     *
     * @param fragmentNum fragment number to check
     * @return true if fragment has been received
     */
    public boolean received(int fragmentNum);

    /**
     * <p>Check if the entire message has been received completely.
     *
     * @return true if message has been completely received
     */
    public boolean receivedComplete();

    /**
     * <p>Number of fragments acked in this bitfield.
     * Faster than looping through {@link #received}.
     *
     * @return number of fragments acked
     * @since 0.9.16
     */
    public int ackCount();

    /**
     * <p>Highest fragment number acked in this bitfield.
     * @return highest fragment number acked, or -1 if none
     * @since 0.9.16
     */
    public int highestReceived();
}
