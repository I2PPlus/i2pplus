package net.i2p.sam;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by human in 2004 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import java.io.IOException;
import java.nio.ByteBuffer;
import net.i2p.data.Destination;

/**
 * <p>Interface for sending streaming data to a SAM client.
 */

interface SAMStreamReceiver {
    /**
     * <p>Sends the result of a stream send operation.
     * @param id the stream connection ID the answer belongs to
     * @param result the result code sent to the client, such as OK or TIMEOUT
     * @param bufferState state of the buffer
     * @throws IOException if writing to the client socket fails
     */
    public void streamSendAnswer( int id, String result, String bufferState ) throws IOException;

    /**
     * <p>Notifies that the outwards buffer is free for writing.
     * @param id the stream connection ID whose send buffer has drained
     * @throws IOException if writing to the client socket fails
     */
    public void notifyStreamSendBufferFree( int id ) throws IOException;

    /**
     * <p>Notify about a new incoming connection.
     *
     * @param id New connection id
     * @param dest Destination sent to the client in base64 form
     * @throws IOException if writing to the client socket fails
     */
    public void notifyStreamIncomingConnection ( int id, Destination dest ) throws IOException;

    /**
     * <p>Notify about a new outgoing connection.
     *
     * @param id New connection id
     * @param result status code sent in the STREAM STATUS reply
     * @param msg Message, may be null
     * @throws IOException if writing to the client socket fails
     */
    public void notifyStreamOutgoingConnection(int id, String result, String msg) throws IOException;

    /**
     * <p>Transmit a byte array from I2P to a SAM client.
     *
     * @param id Connection id the bytes were received on
     * @param data Byte array to be received
     * @throws IOException if writing to the client socket fails
     */
    public void receiveStreamBytes(int id, ByteBuffer data) throws IOException;

    // FIXME: this interface should be cleaner
    /**
     * <p>Notify that a connection has been closed.
     *
     * @param id Connection id that was closed
     * @param result Disconnection reason ("OK" or something else)
     * @param msg Error message, if any
     * @throws IOException if writing to the client socket fails
    */
    public void notifyStreamDisconnection(int id, String result, String msg) throws IOException;

    /**
     * <p>Stop receiving data.
     *
     */
    public void stopStreamReceiving();
}
