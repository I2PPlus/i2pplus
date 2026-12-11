package net.i2p.data.i2cp;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.DataStructureImpl;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * <p>Defines the structure for why abuse was reported either by the client to
 * the router or by the router to the client.
 *
 */
public class AbuseReason extends DataStructureImpl {
    /** <p>Text description of the abuse reason. */
    private String _reason;

    /**
     * <p>Create a new abuse reason.
     */
    public AbuseReason() { /* required for I2CP deserialization */ }

    /**
     * <p>Abuse reason text.
     *
     * @return the abuse reason
     */
    public String getReason() {
        return _reason;
    }

    /**
     * <p>New abuse reason text.
     *
     * @param reason the abuse reason
     */
    public void setReason(String reason) {
        _reason = reason;
    }

    /** <p>Reads the abuse reason from a stream. */
    @Override
    public void readBytes(InputStream in) throws DataFormatException, IOException {
        _reason = DataHelper.readString(in);
    }

    /** <p>Writes the abuse reason to a stream. */
    @Override
    public void writeBytes(OutputStream out) throws DataFormatException, IOException {
        if (_reason == null) throw new DataFormatException("Invalid abuse reason");
        DataHelper.writeString(out, _reason);
    }

    /** <p>Compares this abuse reason with another object for equality. */
    @Override
    public boolean equals(Object object) {
        if ((object == null) || !(object instanceof AbuseReason)) return false;
        return DataHelper.eq(_reason, ((AbuseReason) object).getReason());
    }

    /** <p>Hash code derived from the reason string. */
    @Override
    public int hashCode() {
        return DataHelper.hashCode(_reason);
    }

    /** <p>Returns a string representation of this abuse reason. */
    @Override
    public String toString() {
        return "[AbuseReason: " + _reason + "]";
    }
}
