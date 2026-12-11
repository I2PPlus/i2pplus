package net.i2p.crypto.eddsa.math;

import java.io.Serializable;

/**
 * <p>An EdDSA finite field. Includes several pre-computed values.
 *
 */
public class Field implements Serializable {
    /** <p>Pinned for serialized-form compatibility. */
    private static final long serialVersionUID = 8746587465875676L;

    /**
     * <p>The field's additive identity.
     */
    public final FieldElement ZERO;
    /**
     * <p>The field's multiplicative identity.
     */
    public final FieldElement ONE;
    /**
     * <p>The field element two.
     */
    public final FieldElement TWO;
    /**
     * <p>The field element four.
     */
    public final FieldElement FOUR;
    /**
     * <p>The field element five.
     */
    public final FieldElement FIVE;
    /**
     * <p>The field element eight.
     */
    public final FieldElement EIGHT;

    /** <p>The bit length of field elements. */
    private final int b;
    /** <p>The field prime q. */
    private final FieldElement q;

    /**
     * <p>The value q - 2.
     */
    private final FieldElement qm2;

    /**
     * <p>(q-5) / 8.
     */
    private final FieldElement qm5d8;

    /** <p>The encoding for field elements. */
    private final Encoding enc;

    /**
     * <p>Create a finite field.
     *
     * @param b the bit length
     * @param q the field prime
     * @param enc the Encoding that converts field elements to and from bytes
     */
    public Field(int b, byte[] q, Encoding enc) {
        this.b = b;
        this.enc = enc;
        this.enc.setField(this);

        this.q = fromByteArray(q);

        // Set up constants
        ZERO = fromByteArray(Constants.ZERO);
        ONE = fromByteArray(Constants.ONE);
        TWO = fromByteArray(Constants.TWO);
        FOUR = fromByteArray(Constants.FOUR);
        FIVE = fromByteArray(Constants.FIVE);
        EIGHT = fromByteArray(Constants.EIGHT);

        // Precompute values
        qm2 = this.q.subtract(TWO);
        qm5d8 = this.q.subtract(FIVE).divide(EIGHT);
    }

    /**
     * <p>Create a field element from a byte array.
     *
     * @param x the byte array
     * @return the field element
     */
    public final FieldElement fromByteArray(byte[] x) {
        return enc.decode(x);
    }

    /**
     * <p>Return the bit length.
     *
     * @return the bit length
     */
    public int getb() {
        return b;
    }

    /**
     * <p>Return the field prime.
     *
     * @return the field prime
     */
    public FieldElement getQ() {
        return q;
    }

    /**
     * <p>Return q - 2.
     *
     * @return q - 2
     */
    public FieldElement getQm2() {
        return qm2;
    }

    /**
     * <p>Return (q - 5) / 8.
     *
     * @return (q - 5) / 8
     */
    public FieldElement getQm5d8() {
        return qm5d8;
    }

    /**
     * <p>Return the encoding for field elements, which converts them to and from bytes.
     *
     * @return the Encoding that converts field elements to and from bytes
     */
    public Encoding getEncoding() {
        return enc;
    }

    /**
     * <p>Return the hash code.
     *
     * @return the hash code
     */
    @Override
    public int hashCode() {
        return q.hashCode();
    }

    /**
     * <p>Compare for equality.
     *
     * @param obj the object
     * @return true if equal
     */
    @Override
    public boolean equals(Object obj) {
        if (!(obj instanceof Field)) return false;
        Field f = (Field) obj;
        return b == f.b && q.equals(f.q);
    }
}
