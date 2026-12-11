package net.i2p.data.i2cp;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * <p>Defines the base message implementation.
 * <p>
 * As of 0.9.48, does NOT extend DataStructureImpl.
 *
 */
public abstract class I2CPMessageImpl implements I2CPMessage {

    /**
     * <p>I2CPMessageImpl.
     */
    public I2CPMessageImpl() {} // nop

    /**
     * <p>
     * Validate the type and size of the message, and then read the message into the data structures.
     *
     * @throws IOException if there's an error reading from the stream
     */
    @Override
    public void readMessage(InputStream in) throws I2CPMessageException, IOException {
        int length;
        try {
            length = (int) DataHelper.readLong(in, 4);
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("Error reading the length bytes", dfe);
        }
        if (length > I2CPMessageHandler.MAX_LENGTH)
            throw new I2CPMessageException("Invalid message length specified");
        if (length < 0)
            throw new I2CPMessageException("Negative message length");
        int type = in.read();
        if (type < 0) {
            throw new EOFException();
        }
        readMessage(in, length, type);
    }

    /**
     * <p>Read the body into the data structures.
     *
     * @param length number of bytes in the message payload
     * @throws IOException if there's an error reading from the stream
     */
    @Override
    public void readMessage(InputStream in, int length, int type) throws I2CPMessageException, IOException {
        if (type != getType()) {
            throw new I2CPMessageException("Invalid message type (found: " + type + " supported: " + getType() + " class: " + getClass().getName() + ")");
        }
        if (length < 0) {
            throw new IOException("Negative payload size");
        }

        doReadMessage(in, length);
    }

    /**
     * <p>Read in the payload part of the message (after the initial 4 byte size and 1
     * byte type).
     *
     * @param buf positioned just past the 4 byte size and 1 byte type header
     * @param size how many payload bytes remain to be read
     * @throws I2CPMessageException if the message format is invalid
     * @throws IOException if there's an error reading from the stream
     */
    protected abstract void doReadMessage(InputStream buf, int size) throws I2CPMessageException, IOException;

    /**
     * <p>Write out the payload part of the message (not including the 4 byte size and
     * 1 byte type).
     *
     * @return byte array
     * @throws I2CPMessageException if the message cannot be written
     * @throws IOException if there's an error writing to the stream
     */
    protected abstract byte[] doWriteMessage() throws I2CPMessageException, IOException;

    /**
     * <p>Write out the full message to the stream, including the 4 byte size and 1
     * byte type header.
     *
     * @throws IOException if there's an error writing to the stream
     */
    @Override
    public void writeMessage(OutputStream out) throws I2CPMessageException, IOException {
        byte[] data = doWriteMessage();
        try {
            DataHelper.writeLong(out, 4, data.length);
            out.write((byte) getType());
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("Unable to write the message length or type", dfe);
        }
        out.write(data);
    }

    /**
     * <p>
     * Read the message from the stream, wrapping I2CPMessageException in {@link DataFormatException}.
     *
     * @param in the input stream to read from
     * @throws DataFormatException if the message format is invalid
     * @throws IOException if there's an error reading from the stream
     */
    public void readBytes(InputStream in) throws DataFormatException, IOException {
        try {
            readMessage(in);
        } catch (I2CPMessageException ime) {
            throw new DataFormatException("Error reading the message", ime);
        }
    }

    /**
     * <p>Write the message to the stream, wrapping I2CPMessageException in DataFormatException.
     *
     * @param out the output stream to write to
     * @throws DataFormatException if the message cannot be written
     * @throws IOException if there's an error writing to the stream
     */
    public void writeBytes(OutputStream out) throws DataFormatException, IOException {
        try {
            writeMessage(out);
        } catch (I2CPMessageException ime) {
            throw new DataFormatException("Error writing the message", ime);
        }
    }

    /**
     * <p>Return the SessionId for this type of message.
     * Most but not all message types include a SessionId.
     * The ones that do already define getSessionId(), but some return a SessionId and
     * some return a long, so we define a new method here.
     *
     * @return null always. Extending classes with a SessionId must override.
     * @since 0.9.21
     */
    @Override
    public SessionId sessionId() {
        return null;
    }
}
