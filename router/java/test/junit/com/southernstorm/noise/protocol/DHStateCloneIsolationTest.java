package com.southernstorm.noise.protocol;

import static org.junit.Assert.*;

import net.i2p.crypto.KeyPair;
import net.i2p.data.PrivateKey;
import net.i2p.data.PublicKey;
import net.i2p.router.crypto.ratchet.Elg2KeyPair;

import org.junit.Test;

/**
 * <p>A Diffie-Hellman state clones by copying its key material, not by sharing it.
 * A handshake state is cloned whenever Noise forks a session, and both copies then
 * write into, and destroy, their own keys: a clone that shared the arrays would see
 * the parent's key change under it, and destroying either one would zero the other's.
 *
 * @since 0.9.72+
 */
public class DHStateCloneIsolationTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for
     * each one; the class carries no per-test state.
     *
     * @since 0.9.72+
     */
    public DHStateCloneIsolationTest() {}

    /**
     * <p>Fills a new array with one byte, so each key in a test is a distinct,
     * recognisable value.
     *
     * @param b the byte to fill with
     * @param len the length of the array
     * @return a filled array of the given length
     */
    private static byte[] filled(byte b, int len) {
        byte[] rv = new byte[len];
        for (int i = 0; i < len; i++) {
            rv[i] = b;
        }
        return rv;
    }

    /**
     * <p>A key factory handing back one fixed pair, enough to drive
     * {@link Curve25519DHState#generateKeyPair()} down the Elligator2 branch
     * without a router context.
     *
     * @since 0.9.72+
     */
    private static final class OnePairFactory implements net.i2p.crypto.KeyFactory {

        /** <p>The pair every call returns. */
        private final KeyPair _pair;

        /**
         * <p>Factory for one pair.
         *
         * @param pair the pair to hand back
         */
        OnePairFactory(KeyPair pair) {
            _pair = pair;
        }

        @Override
        public KeyPair getKeys() {
            return _pair;
        }
    }

    /**
     * <p>A Curve25519 state with both keys set, no factory needed because the
     * keys are written directly rather than generated.
     *
     * @return a state holding a private and a public key
     */
    private static Curve25519DHState curveStateWithKeys(byte privByte, byte pubByte) {
        Curve25519DHState dh = new Curve25519DHState(null);
        dh.setKeys(filled(privByte, 32), 0, filled(pubByte, 32), 0);
        return dh;
    }

    /**
     * <p>The clone's public key is its own array: writing a different key into
     * the clone leaves the original's bytes alone. A shallow clone shares the
     * array, so the original reads back what was written to the clone.
     *
     * @throws CloneNotSupportedException if the state refuses to clone
     */
    @Test
    public void testClonedCurve25519StateHasItsOwnPublicKey() throws CloneNotSupportedException {
        Curve25519DHState original = curveStateWithKeys((byte) 0x11, (byte) 0x22);
        Curve25519DHState copy = original.clone();
        copy.setPublicKey(filled((byte) 0x33, 32), 0);
        byte[] out = new byte[32];
        original.getPublicKey(out, 0);
        assertArrayEquals("the original's public key changed when the clone was written",
                          filled((byte) 0x22, 32), out);
    }

    /**
     * <p>Destroying the clone leaves the original's key material intact and the
     * original still usable. A shallow clone shares the arrays, so the clone's
     * destroy() zeroes the parent's private and public keys as well.
     *
     * @throws CloneNotSupportedException if the state refuses to clone
     */
    @Test
    public void testDestroyingTheCloneLeavesTheOriginalKey() throws CloneNotSupportedException {
        Curve25519DHState original = curveStateWithKeys((byte) 0x44, (byte) 0x55);
        Curve25519DHState copy = original.clone();
        copy.destroy();
        byte[] out = new byte[32];
        original.getPublicKey(out, 0);
        assertArrayEquals("destroying the clone zeroed the original's public key",
                          filled((byte) 0x55, 32), out);
        original.getPrivateKey(out, 0);
        assertArrayEquals("destroying the clone zeroed the original's private key",
                          filled((byte) 0x44, 32), out);
        assertTrue("the original lost its key state", original.hasPrivateKey());
    }

    /**
     * <p>The Elligator2-encoded public key is a separate allocation, so it has to
     * be copied rather than pointed at: destroying the clone must leave the
     * original able to return the encoding it generated.
     *
     * @throws CloneNotSupportedException if the state refuses to clone
     */
    @Test
    public void testClonedCurve25519StateKeepsOwnEncodedKey() throws CloneNotSupportedException {
        byte[] enc = filled((byte) 0x66, 32);
        PublicKey pub = new PublicKey();
        pub.setData(filled((byte) 0x77, 256));
        PrivateKey priv = new PrivateKey();
        priv.setData(filled((byte) 0x88, 256));
        KeyPair pair = new Elg2KeyPair(pub, priv, enc);
        Curve25519DHState original = new Curve25519DHState(new OnePairFactory(pair));
        original.generateKeyPair();
        assertTrue("the state did not keep an encoded public key",
                   original.hasEncodedPublicKey());
        Curve25519DHState copy = original.clone();
        copy.clearKey();
        byte[] out = new byte[32];
        original.getEncodedPublicKey(out, 0);
        assertArrayEquals("clearing the clone destroyed the original's encoded key", enc, out);
    }

    /**
     * <p>A hybrid ML-KEM state clones the same way: the clone's public key is its
     * own array, so writing a key into the clone leaves the original's bytes alone.
     *
     * @throws CloneNotSupportedException if the state refuses to clone
     */
    @Test
    public void testClonedMLKEMStateHasItsOwnPublicKey() throws CloneNotSupportedException {
        MLKEMDHState original = new MLKEMDHState(true, NoiseInit.PatternID.IKHFS_512);
        int len = original.getPublicKeyLength();
        original.setPublicKey(filled((byte) 0x22, len), 0);
        MLKEMDHState copy = original.clone();
        copy.setPublicKey(filled((byte) 0x33, len), 0);
        byte[] out = new byte[len];
        original.getPublicKey(out, 0);
        assertArrayEquals("the original's ML-KEM public key changed when the clone was written",
                          filled((byte) 0x22, len), out);
    }

    /**
     * <p>The clone keeps the parameter set of the state it came from, since the
     * key lengths, and therefore the wire format of the handshake, follow from it.
     *
     * @throws CloneNotSupportedException if the state refuses to clone
     */
    @Test
    public void testClonedMLKEMStateKeepsTheParameterSet() throws CloneNotSupportedException {
        NoiseInit.PatternID[] patterns = {
            NoiseInit.PatternID.IKHFS_512, NoiseInit.PatternID.XKHFS_768,
            NoiseInit.PatternID.IKHFS_1024
        };
        for (NoiseInit.PatternID pattern : patterns) {
            MLKEMDHState original = new MLKEMDHState(true, pattern);
            MLKEMDHState copy = original.clone();
            assertEquals("the clone changed the ML-KEM parameter set for " + pattern,
                         original.getPublicKeyLength(), copy.getPublicKeyLength());
        }
    }

    /**
     * <p>A Bob-side hybrid state holds no private key, so cloning it must neither
     * fail nor invent one, and the clone's public key must still be its own.
     *
     * @throws CloneNotSupportedException if the state refuses to clone
     */
    @Test
    public void testCloningABobMLKEMStateCopiesNoPrivateKey() throws CloneNotSupportedException {
        MLKEMDHState original = new MLKEMDHState(false, NoiseInit.PatternID.XKHFS_768_SSU2);
        int len = original.getPublicKeyLength();
        original.setPublicKey(filled((byte) 0x44, len), 0);
        MLKEMDHState copy = original.clone();
        copy.setPublicKey(filled((byte) 0x55, len), 0);
        byte[] out = new byte[len];
        original.getPublicKey(out, 0);
        assertArrayEquals("the Bob-side original's key changed when the clone was written",
                          filled((byte) 0x44, len), out);
    }
}
