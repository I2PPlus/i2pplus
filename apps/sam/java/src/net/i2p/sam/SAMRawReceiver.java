package net.i2p.sam;
/**
 * <p>free (adj.): unencumbered; not under the control of others
 * Written by human in 2004 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import java.io.IOException;

/**
 * <p>Interface for sending raw data to a SAM client.
 */
interface SAMRawReceiver {

    /**
     * <p>Send a byte array to a SAM client, without informations
     * regarding the sender.
     *
     * @param data Byte array to be received
     * @param proto I2CP protocol
     * @param fromPort I2CP from port
     * @param toPort I2CP to port
     * @throws IOException if an I/O error occurs
     */
    public void receiveRawBytes(byte[] data, int proto, int fromPort, int toPort) throws IOException;

    /**
     * <p>Stop receiving data.
     *
     */
    public void stopRawReceiving();
}
