package net.i2p.client.datagram;

import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Properties;

/**
 * <p>Class for creating and loading I2P repliable datagrams version 3.
 * Ref: Proposal 163.
 * <figure class="diagram">
 * <svg class="dgm" viewBox="0 0 940 120" role="img" aria-labelledby="dg3-title dg3-desc" xmlns="http://www.w3.org/2000/svg" style="min-width:940px">
 * <title id="dg3-title">Datagram 3 on the wire</title>
 * <desc id="dg3-desc">A version 3 repliable datagram is the 32-byte hash of the sender's destination, two flag bytes, optional properties, and the payload. It carries no signature. Widths are not to scale.</desc>
 * <text class="dgm-heading" x="24" y="26">Datagram 3, proposal 163 - widths not to scale</text>
 * <rect class="dgm-store" x="24" y="40" width="200" height="56" rx="6"/>
 * <text class="dgm-name" x="124" y="62" text-anchor="middle">fromHash</text>
 * <text class="dgm-sub" x="124" y="80" text-anchor="middle">32 B, the sender's hash</text>
 * <rect class="dgm-node" x="232" y="40" width="90" height="56" rx="6"/>
 * <text class="dgm-name" x="277" y="62" text-anchor="middle">flags</text>
 * <text class="dgm-sub" x="277" y="80" text-anchor="middle">2 B</text>
 * <rect class="dgm-node dgm-optional" x="330" y="40" width="200" height="56" rx="6"/>
 * <text class="dgm-name" x="430" y="62" text-anchor="middle">options</text>
 * <text class="dgm-sub" x="430" y="80" text-anchor="middle">2 B length + properties</text>
 * <rect class="dgm-focal" x="538" y="40" width="378" height="56" rx="6"/>
 * <text class="dgm-name" x="727" y="62" text-anchor="middle">payload</text>
 * <text class="dgm-sub" x="727" y="80" text-anchor="middle">the message, nothing signs it</text>
 * </svg>
 * </figure>
 *
 * @since 0.9.66
 */
public class Datagram3 {

    /** <p>The sender's hash. */
    private final Hash _from;
    /** <p>The data carried by the datagram. */
    private final byte[] _payload;
    /** <p>The options sent along with the datagram. */
    private final Properties _options;

    /** <p>Smallest datagram that can be parsed. */
    private static final int MIN_DGRAM_SIZE = 32 + 2;
    /** <p>Largest datagram buffer allocated. */
    private static final int MAX_DGRAM_BUFSIZE = 61 * 1024;
    /** <p>Mask for the version bits of the first byte. */
    private static final byte VERSION_MASK = 0x0f;
    /** <p>Flag saying the options follow. */
    private static final byte OPTIONS = 0x10;
    /** <p>The version of this datagram format. */
    private static final byte VERSION = 3;

    /**
     * <p>As returned from {@link #load(I2PAppContext, I2PSession, byte[])}.
     *
     * @param dest the sender's hash
     * @param data the data carried by the datagram
     * @param options the options sent with the datagram
     */
    private Datagram3(Hash dest, byte[] data, Properties options) {
        _from = dest;
        _payload = data;
        _options = options;
    }

    /**
     * <p>Make a repliable I2P datagram3 containing the specified payload.
     *
     * @param ctx non-null
     * @param session non-null
     * @param payload non-null Bytes to be contained in the I2P datagram.
     * @return non-null, throws on all errors
     * @throws DataFormatException if payload is too big
     */
    public static byte[] make(I2PAppContext ctx, I2PSession session, byte[] payload) throws DataFormatException {
        return make(ctx, session, payload, null);
    }

    /**
     * <p>Make a repliable I2P datagram3 containing the specified payload.
     *
     * @param ctx non-null
     * @param session non-null
     * @param payload non-null Bytes to be contained in the I2P datagram.
     * @param options may be null
     * @return non-null, throws on all errors
     * @throws DataFormatException if payload is too big
     */
    public static byte[] make(I2PAppContext ctx, I2PSession session, byte[] payload, Properties options) throws DataFormatException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(payload.length + 34);
        try {
            out.write(session.getMyDestination().calculateHash().getData());
            out.write((byte) 0); // high byte flags
            byte flags = VERSION;
            if (options != null && !options.isEmpty()) flags |= OPTIONS;
            out.write(flags); // low byte flags
            if (options != null && !options.isEmpty()) DataHelper.writeProperties(out, options);
            out.write(payload);
            if (out.size() > MAX_DGRAM_BUFSIZE) throw new DataFormatException("Too big");
        } catch (IOException ioe) { /* ignored */ }
        return out.toByteArray();
    }

    /**
     * <p>Load an I2P repliable datagram3.
     *
     * @param ctx non-null
     * @param session non-null
     * @param dgram non-null I2P repliable datagram to be loaded
     * @return non-null, throws on all errors
     * @throws DataFormatException If there is an error in the datagram format
     */
    public static Datagram3 load(I2PAppContext ctx, I2PSession session, byte[] dgram) throws DataFormatException {
        if (dgram.length < MIN_DGRAM_SIZE) throw new DataFormatException("Datagram3 too small: " + dgram.length);
        ByteArrayInputStream in = new ByteArrayInputStream(dgram);
        try {
            Hash rxDest = Hash.create(in);
            in.read(); // ignore high byte of flags
            int flags = in.read();
            int version = flags & VERSION_MASK;
            if (version != VERSION) throw new DataFormatException("Bad version " + version);
            int optlen = 0;
            Properties options = null;
            if ((flags & OPTIONS) != 0) {
                in.mark(0);
                optlen = (int) DataHelper.readLong(in, 2);
                if (optlen > 0) {
                    in.reset();
                    if (in.available() < optlen) throw new DataFormatException("too small for options: " + dgram.length);
                    options = DataHelper.readProperties(in, null, true);
                }
                optlen += 2;
            }
            int datalen = dgram.length - (Hash.HASH_LENGTH + 2 + optlen);
            byte[] payload = new byte[datalen];
            System.arraycopy(dgram, Hash.HASH_LENGTH + 2 + optlen, payload, 0, datalen);
            return new Datagram3(rxDest, payload, options);
        } catch (IOException e) {
            throw new DataFormatException("Error loading datagram", e);
        }
    }

    /**
     * <p>The payload carried by an I2P repliable datagram (previously loaded
     * with the load() method).
     *
     * @return A byte array containing the datagram payload
     */
    public byte[] getPayload() {
        return _payload;
    }

    /**
     * <p>The sender of an I2P repliable datagram (previously loaded with the
     * load() method).
     *
     * @return The Hash of the Destination of the I2P repliable datagram sender
     */
    public Hash getSender() {
        return _from;
    }

    /**
     * <p>The options of an I2P repliable datagram (previously loaded with the
     * load() method), if any.
     *
     * @return options or null
     */
    public Properties getOptions() {
        return _options;
    }
}
