package net.i2p.crypto.eddsa.math.bigint;

import net.i2p.crypto.eddsa.math.Field;
import net.i2p.crypto.eddsa.math.FieldElement;

import java.io.Serializable;
import java.math.BigInteger;

/**
 * <p>A particular element of the field \Z/(2^255-19).
 */
public class BigIntegerFieldElement extends FieldElement implements Serializable {
    /** <p>Pinned for serialized-form compatibility. */
    private static final long serialVersionUID = 4890398908392808L;

    /**
     * <p>Variable is package private for encoding.
     */
    final BigInteger bi;

    /**
     * <p>Creates a new field element from a BigInteger value.
     *
     * @param f the field this element belongs to
     * @param bi the BigInteger value
     */
    public BigIntegerFieldElement(Field f, BigInteger bi) {
        super(f);
        this.bi = bi;
    }

    @Override
    public boolean isNonZero() {
        return !bi.equals(BigInteger.ZERO);
    }

    @Override
    public FieldElement add(FieldElement val) {
        return new BigIntegerFieldElement(f, bi.add(((BigIntegerFieldElement) val).bi)).mod(f.getQ());
    }

    @Override
    public FieldElement addOne() {
        return new BigIntegerFieldElement(f, bi.add(BigInteger.ONE)).mod(f.getQ());
    }

    @Override
    public FieldElement subtract(FieldElement val) {
        return new BigIntegerFieldElement(f, bi.subtract(((BigIntegerFieldElement) val).bi)).mod(f.getQ());
    }

    @Override
    public FieldElement subtractOne() {
        return new BigIntegerFieldElement(f, bi.subtract(BigInteger.ONE)).mod(f.getQ());
    }

    @Override
    public FieldElement negate() {
        return f.getQ().subtract(this);
    }

    @Override
    public FieldElement divide(FieldElement val) {
        return divide(((BigIntegerFieldElement) val).bi);
    }

    /**
     * <p>Divide by a BigInteger.
     *
     * @param val the value to divide by
     * @return the quotient, reduced to the range 0 to q-1
     */
    public FieldElement divide(BigInteger val) {
        return new BigIntegerFieldElement(f, bi.divide(val)).mod(f.getQ());
    }

    @Override
    public FieldElement multiply(FieldElement val) {
        return new BigIntegerFieldElement(f, bi.multiply(((BigIntegerFieldElement) val).bi)).mod(f.getQ());
    }

    @Override
    public FieldElement square() {
        return multiply(this);
    }

    @Override
    public FieldElement squareAndDouble() {
        FieldElement sq = square();
        return sq.add(sq);
    }

    @Override
    public FieldElement invert() {
        return new BigIntegerFieldElement(f, bi.modInverse(((BigIntegerFieldElement) f.getQ()).bi));
    }

    /**
     * <p>Return this field element modulo m.
     *
     * @param m the modulus, in practice the field prime {@code f.getQ()}
     * @return this element reduced modulo m
     */
    public FieldElement mod(FieldElement m) {
        return new BigIntegerFieldElement(f, bi.mod(((BigIntegerFieldElement) m).bi));
    }

    /**
     * <p>Return this field element to the power e modulo m.
     *
     * @param e the exponent, which must not be negative
     * @param m the modulus, in practice the field prime {@code f.getQ()}
     * @return this element raised to the power e, modulo m
     */
    public FieldElement modPow(FieldElement e, FieldElement m) {
        return new BigIntegerFieldElement(f, bi.modPow(((BigIntegerFieldElement) e).bi, ((BigIntegerFieldElement) m).bi));
    }

    /**
     * <p>Return this field element to the power e.
     *
     * @param e the exponent, which must not be negative
     * @return this element raised to the power e, reduced modulo the field's q
     */
    public FieldElement pow(FieldElement e) {
        return modPow(e, f.getQ());
    }

    @Override
    public FieldElement pow22523() {
        return pow(f.getQm5d8());
    }

    /**
     * <p>Conditional move.
     *
     * @since 0.9.36
     */
    @Override
    public FieldElement cmov(FieldElement val, int b) {
        // Not constant-time, but it doesn't really matter because none of the underlying BigInteger operations
        // are either, so there's not much point in trying hard here ...
        return b == 0 ? this : val;
    }

    @Override
    public int hashCode() {
        return bi.hashCode();
    }

    @Override
    public boolean equals(Object obj) {
        if (!(obj instanceof BigIntegerFieldElement)) return false;
        BigIntegerFieldElement fe = (BigIntegerFieldElement) obj;
        return bi.equals(fe.bi);
    }

    @Override
    public String toString() {
        return "[BigIntegerFieldElement val=" + bi + "]";
    }
}
