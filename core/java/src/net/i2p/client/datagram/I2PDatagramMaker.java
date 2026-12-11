package net.i2p.client.datagram;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by human in 2004 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;
import net.i2p.crypto.DSAEngine;
import net.i2p.crypto.SHA256Generator;
import net.i2p.crypto.SigType;
import net.i2p.data.DataFormatException;
import net.i2p.data.Hash;
import net.i2p.data.Signature;
import net.i2p.data.SigningPrivateKey;
import net.i2p.util.Log;
import net.i2p.util.SimpleByteCache;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

/**
 * <p>Class for creating I2P repliable datagrams.  Note that objects of this class
 * are NOT THREAD SAFE!
 *
 */
public final class I2PDatagramMaker {

    /** <p>Starting size of the datagram buffer, in bytes. */
    private static final int INIT_DGRAM_BUFSIZE = 2*1024;
    /** <p>Largest datagram that can be made, in bytes. */
    private static final int MAX_DGRAM_BUFSIZE = 61*1024;

    /** <p>Hashes the datagram contents. */
    private final SHA256Generator hashGen = SHA256Generator.getInstance();
    /** <p>Signs the datagram. */
    private final DSAEngine dsaEng = DSAEngine.getInstance();

    /** <p>Key that signs the datagrams. */
    private SigningPrivateKey sxPrivKey;
    /** <p>This maker's destination, embedded in each datagram. */
    private byte[] sxDestBytes;

    /** <p>Buffer the datagram is assembled in. */
    private final ByteArrayOutputStream sxDGram = new ByteArrayOutputStream(INIT_DGRAM_BUFSIZE);

    /**
     * <p>An I2PDatagramMaker able to create I2P repliable datagrams going to be
     * sent through the specified I2PSession.
     * <p>
     * Does NOT support LS2 offline keys!
     *
     * @param session I2PSession used to send I2PDatagrams through
     * @throws IllegalArgumentException if session has offline keys
     */
    public I2PDatagramMaker(I2PSession session) {
        this.setI2PDatagramMaker(session);
    }

    /**
     * <p>An I2PDatagramMaker with no session yet;
     * use setI2PDatagramMaker to set the parameters.
     */
    public I2PDatagramMaker() {
        // nop
    }

    /**
     * <p>Does NOT support LS2 offline keys!
     *
     * @param session I2PSession used to send I2PDatagrams through
     * @throws IllegalArgumentException if session has offline keys
     */
    public void setI2PDatagramMaker(I2PSession session) {
        if (session.isOffline()) throw new IllegalArgumentException("Offline keys unsupported");
        sxPrivKey = session.getPrivateKey();
        sxDestBytes = session.getMyDestination().toByteArray();
    }

    /**
     * <p>Make a repliable I2P datagram containing the specified payload.
     * <p>
     * Format is:
     * <ol>
     * <li>Destination (387+ bytes)
     * <li>Signature (40+ bytes, type and length as implied by signing key type in the Destination)
     * <li>Payload
     * </ol>
     * <p>
     * Maximum datagram size is ~64KB, so maximum payload size is a little less.
     * Practical maximum is a few KB less due to
     * Destination and Garlic overhead. 10 KB or less is recommended for best results.
     * <p>
     * For DSA_SHA1 Destinations, the signature is of the SHA-256 Hash of the payload.
     * <p>
     * As of 0.9.14, for non-DSA_SHA1 Destinations, the signature is of the payload itself.
     *
     * @param payload non-null Bytes to be contained in the I2P datagram.
     * @return null on error
     * @throws IllegalArgumentException if payload is too big
     * @throws IllegalStateException if Destination signature type unsupported
     */
    public byte[] makeI2PDatagram(byte[] payload) {
        sxDGram.reset();

        try {
            sxDGram.write(sxDestBytes);
            SigType type = sxPrivKey.getType();
            if (type == null) throw new IllegalStateException("Unsupported Signature Type");

            Signature sig;
            if (type == SigType.DSA_SHA1) {
                byte[] hash = SimpleByteCache.acquire(Hash.HASH_LENGTH);
                // non-caching
                hashGen.calculateHash(payload, 0, payload.length, hash, 0);
                sig = dsaEng.sign(hash, sxPrivKey);
                SimpleByteCache.release(hash);
            } else {
                sig = dsaEng.sign(payload, sxPrivKey);
            }
            if (sig == null)
                throw new IllegalStateException("signature failed");
            sig.writeBytes(sxDGram);
            sxDGram.write(payload);
            if (sxDGram.size() > MAX_DGRAM_BUFSIZE)
                throw new IllegalArgumentException("Too big");
            return sxDGram.toByteArray();
        } catch (IOException e) {
            Log log = I2PAppContext.getGlobalContext().logManager().getLog(I2PDatagramMaker.class);
            log.error("Caught IOException (Datagram maker error)", e);
            return null;
        } catch (DataFormatException e) {
            Log log = I2PAppContext.getGlobalContext().logManager().getLog(I2PDatagramMaker.class);
            log.error("Caught DataFormatException (Datagram maker error)", e);
            return null;
        }
    }
}
