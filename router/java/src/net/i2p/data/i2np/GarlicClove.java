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
import net.i2p.I2PAppContext;
import net.i2p.data.Certificate;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.DataStructureImpl;
import net.i2p.util.Log;

/**
 * <p>Contains one deliverable message encrypted to a router along with instructions
 * and a certificate 'paying for' the delivery.
 * <p>
 * Note that certificates are always the null certificate at this time, others are unimplemented.
 *
 */
public class GarlicClove extends DataStructureImpl {

    /** <p>Pinned for serialized-form compatibility. */
    private static final long serialVersionUID = 1L;
    /** <p>Application context for logging and configuration. */
    private transient final I2PAppContext _context;
    /** <p>How and where to deliver this clove. */
    private DeliveryInstructions _instructions;
    /** <p>The message payload wrapped in this clove. */
    private I2NPMessage _msg;
    /** <p>Unique identifier for this clove. */
    private long _cloveId;
    /** <p>Time after which this clove expires. */
    private long _expiration;
    /** <p>Certificate authorizing delivery (always null certificate currently). */
    private Certificate _certificate;

    /**
     * <p>Creates an empty clove with no id until one is read or set.
     *
     * @param context the app context used to read messages and to log
     */
    public GarlicClove(I2PAppContext context) {
        _context = context;
        _cloveId = -1;
    }

    /**
     * <p>How and where to deliver this clove.
     * @return the delivery instructions, or null until set
     */
    public DeliveryInstructions getInstructions() { return _instructions; }
    /**
     * <p>Delivery instructions for this clove.
     * @param instr the routing instructions this clove is to be delivered under
     */
    public void setInstructions(DeliveryInstructions instr) { _instructions = instr; }
    /**
     * <p>The message payload wrapped in this clove.
     * @return the wrapped I2NP message, or null until set
     */
    public I2NPMessage getData() { return _msg; }
    /**
     * <p>Message payload wrapped in this clove.
     * @param msg the I2NP message this clove carries
     */
    public void setData(I2NPMessage msg) { _msg = msg; }
    /**
     * <p>Unique identifier for this clove.
     * @return the clove id
     */
    public long getCloveId() { return _cloveId; }
    /**
     * <p>Unique identifier for this clove.
     * @param id the unique identifier to record for this clove
     */
    public void setCloveId(long id) { _cloveId = id; }
    /**
     * <p>Time after which this clove expires.
     * @return the expiry time in ms since the epoch, 0 when unset
     */
    public long getExpiration() { return _expiration; }
    /**
     * <p>Time after which this clove expires.
     * @param exp the time in milliseconds since the epoch after which this clove expires
     */
    public void setExpiration(long exp) { _expiration = exp; }
    /**
     * <p>Certificate authorizing delivery of this clove.
     * @return the authorizing certificate, or null when none was set
     */
    public Certificate getCertificate() { return _certificate; }
    /**
     * <p>Certificate authorizing delivery of this clove.
     * @param cert the certificate authorizing delivery of this clove
     */
    public void setCertificate(Certificate cert) { _certificate = cert; }

    /**
     * <p>Read the clove from a stream; not supported.
     * @deprecated unused, use byte array method to avoid copying
     * @throws UnsupportedOperationException always; the byte array overload is
     *                                       used instead
     */
    @Deprecated
    public void readBytes(InputStream in) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Write the clove to a stream; not supported.
     * @deprecated unused, use byte array method to avoid copying
     * @throws UnsupportedOperationException always; the byte array overload is
     *                                       used instead
     */
    @Deprecated
    public void writeBytes(OutputStream out) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Read the clove from a byte array.
     * @param source the array holding the serialized clove
     * @param offset the offset into source at which the clove starts
     * @return the bytes consumed, from offset through the end of the certificate
     * @throws DataFormatException if the delivery instructions, message or
     *                             certificate cannot be parsed
     */
    public int readBytes(byte[] source, int offset) throws DataFormatException {
        int cur = offset;
        _instructions = DeliveryInstructions.create(source, offset);
        cur += _instructions.getSize();
        try {
            I2NPMessageHandler handler = new I2NPMessageHandler(_context);
            cur += handler.readMessage(source, cur);
            _msg = handler.lastRead();
        } catch (I2NPMessageException ime) {
            throw new DataFormatException("Unable to read message from garlic clove", ime);
        }
        _cloveId = DataHelper.fromLong(source, cur, 4);
        cur += 4;
        _expiration = DataHelper.fromLong(source, cur, 8);
        cur += DataHelper.DATE_LENGTH;
        _certificate = Certificate.create(source, cur);
        cur += _certificate.size();
        return cur - offset;
    }

    /**
     * <p>Short format for ECIES-Ratchet, saves 22 bytes.
     * NTCP2-style header, no ID, no separate expiration, no cert.
     *
     * @param source the array holding the serialized ratchet-format clove
     * @param offset the offset into source at which the clove starts
     * @param len the number of bytes of source that make up the clove
     * @throws DataFormatException if the delivery instructions or message cannot
     *                             be parsed
     * @since 0.9.44
     */
    public void readBytesRatchet(byte[] source, int offset, int len) throws DataFormatException {
        _instructions = DeliveryInstructions.create(source, offset);
        int isz = _instructions.getSize();
        try {
            I2NPMessageHandler handler = new I2NPMessageHandler(_context);
            _msg = I2NPMessageImpl.fromRawByteArrayNTCP2(_context, source, offset + isz, len - isz, handler);
            _cloveId = _msg.getUniqueId();
            _expiration = _msg.getMessageExpiration();
            _certificate = Certificate.NULL_CERT;
        } catch (I2NPMessageException ime) {
            throw new DataFormatException("Unable to read message from garlic clove", ime);
        }
    }

    /**
     * <p>Serialized clove.
     *
     * @return the clove in standard (non-ratchet) format, sized by {@link #estimateSize()}
     */
    @Override
    public byte[] toByteArray() {
        byte[] rv = new byte[estimateSize()];
        int offset = _instructions.writeBytes(rv, 0);
        offset = _msg.toByteArray(rv, offset);
        DataHelper.toLong(rv, offset, 4, _cloveId);
        offset += 4;
        DataHelper.toLong(rv, offset, 8, _expiration);
        offset += DataHelper.DATE_LENGTH;
        offset += _certificate.writeBytes(rv, offset);
        if (offset != rv.length) {
            Log log = I2PAppContext.getGlobalContext().logManager().getLog(GarlicClove.class);
            log.error("Clove offset: " + offset + " but estimated length: " + rv.length);
        }
        return rv;
    }

    /**
     * <p>Short format for ECIES-Ratchet, saves 22 bytes.
     * NTCP2-style header, no ID, no separate expiration, no cert.
     *
     * @param tgt the array the clove is written into
     * @param offset the offset into tgt at which to start writing
     * @return the offset just past the ratchet-format clove
     * @since 0.9.44
     */
    public int writeBytesRatchet(byte[] tgt, int offset) {
        offset += _instructions.writeBytes(tgt, offset);
        offset = _msg.toRawByteArrayNTCP2(tgt, offset);
        return offset;
    }

    /**
     * <p>Size of the ratchet-format clove.
     *
     * @return the ratchet-clove size
     * @since 0.9.44
     */
    public int getSizeRatchet() {
        return _instructions.getSize() + _msg.getMessageSize() - 7;
    }

    /**
     * <p>Estimated serialized length of this clove.
     *
     * @return the number of bytes toByteArray will produce for this clove
     */
    public int estimateSize() {
        return _instructions.getSize()
               + _msg.getMessageSize()
               + 4 // cloveId
               + DataHelper.DATE_LENGTH
               + _certificate.size(); // certificate
    }

    /**
     * <p>Compare all clove fields for equality.
     */
    @Override
    public boolean equals(Object obj) {
        if ( (obj == null) || !(obj instanceof GarlicClove))
            return false;
        GarlicClove clove = (GarlicClove)obj;
        return DataHelper.eq(_certificate, clove._certificate) &&
               _cloveId == clove._cloveId &&
               DataHelper.eq(_msg, clove._msg) &&
               _expiration == clove._expiration &&
               DataHelper.eq(_instructions,  clove._instructions);
    }

    /**
     * <p>Hash code covering all clove fields.
     * @return whether h code is present
     */
    @Override
    public int hashCode() {
        return DataHelper.hashCode(_certificate) ^
               (int) _cloveId ^
               DataHelper.hashCode(_msg) ^
               (int) _expiration ^
               DataHelper.hashCode(_instructions);
    }

    /**
     * <p>String form for debugging, showing the instructions, expiration, and data.
     */
    @Override
    public String toString() {
        return _instructions + "\n* Expires: " + DataHelper.formatTime(_expiration) +
               "\n\tCertificate: " + _certificate +
               "\n* Clove ID: " + _cloveId +
               "\n\tData: " + _msg;
    }
}
