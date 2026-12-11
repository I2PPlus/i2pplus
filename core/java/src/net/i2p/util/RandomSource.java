package net.i2p.util;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.I2PAppContext;
import net.i2p.crypto.EntropyHarvester;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;

/**
 * <p>Singleton for whatever PRNG i2p uses.
 *
 */
public class RandomSource extends SecureRandom implements EntropyHarvester {

    /** <p>Pinned for serialized-form compatibility. */
    private static final long serialVersionUID = 1L;
    /**
     * <p>The context this generator was created for.
     */
    protected final transient I2PAppContext _context;

    /**
     * <p>Deprecated - do not instantiate this directly, as you won't get the
     * good one (Fortuna). Use {@link #getInstance()} or
     * {@link net.i2p.I2PAppContext#getGlobalContext}{@code random()} to get the FortunaRandomSource
     * instance.
     *
     * @param context the application context this source is bound to
     */
    public RandomSource(I2PAppContext context) {
        super();
        _context = context;
    }

    /**
     * <p>Singleton for whatever PRNG i2p uses.
     * Same as {@link net.i2p.I2PAppContext#getGlobalContext}{@code random()};
     * use context.random() if you have a context already.
     *
     * @return {@link net.i2p.I2PAppContext#getGlobalContext}{@code random()}
     */
    public static RandomSource getInstance() {
        return I2PAppContext.getGlobalContext().random();
    }

    /**
     * <p>
     * According to the java docs (<a href="https://docs.oracle.com/en/java/javase/17/docs/api/java.base/java/util/Random.html#nextInt(int)">Random.nextInt(int)</a>)
     * nextInt(n) should return a number between 0 and n (including 0 and excluding n).  However, their pseudocode,
     * as well as sun's, kaffe's, and classpath's implementation INCLUDES NEGATIVE VALUES.
     * Ok, so we're going to have it return between 0 and n (including 0, excluding n), since
     * thats what it has been used for.
     * <p>
     * This code unused, see {@link FortunaRandomSource} override.
     */
    @Override
    public int nextInt(int n) {
        if (n == 0) return 0;
        int val = super.nextInt(n);
        if (val < 0) val = 0 - val;
        if (val >= n) val = val % n;
        return val;
    }

    /**
     * <p>This code unused, see FortunaRandomSource override.
     *
     * @return all possible int values, positive and negative
     * @since 0.9.54
     */
    public int signedNextInt() {
        return nextInt();
    }

    /**
     * <p>Like the modified nextInt, nextLong(n) returns a random number from 0 through n,
     * including 0, excluding n.
     * <p>
     * This code unused, see FortunaRandomSource override
     * NOPMD - nextLong(long) doesn't override SecureRandom (added in Java 17).
     *
     * @param n the upper bound, exclusive
     * @return a random long from 0 (inclusive) to n (exclusive)
     */
    public long nextLong(long n) {
        long v = super.nextLong();
        if (v < 0) v = 0 - v;
        if (v >= n) v = v % n;
        return v;
    }

    /**
     * <p>Not part of java.util.SecureRandom, but added since Fortuna supports it.
     * <p>
     * This code unused, see FortunaRandomSource override.
     *
     * @param buf the array to fill with random bytes
     * @param offset where in the array to start writing
     * @param length how many bytes to write at offset
     * @since 0.8.12
     */
    public void nextBytes(byte[] buf, int offset, int length) {
        // inefficient, just in case anybody actually instantiates this
        if (offset == 0 && buf.length == length) {
            nextBytes(buf);
        } else {
            byte[] tmp = new byte[length];
            nextBytes(tmp);
            System.arraycopy(tmp, 0, buf, offset, length);
        }
    }

    /**
     * <p>This random source as an entropy harvester.
     *
     * @return this source, since a PRNG is its own harvester
     */
    public EntropyHarvester harvester() {
        return this;
    }

    /**
     * <p>Feed the given entropy into the generator.
     */
    @Override
    public void feedEntropy(String source, long data, int bitoffset, int bits) {
        if (bitoffset == 0) setSeed(data);
    }

    /**
     * <p>Feed the given entropy into the generator.
     */
    @Override
    public void feedEntropy(String source, byte[] data, int offset, int len) {
        if ((offset == 0) && (len == data.length)) {
            setSeed(data);
        } else {
            setSeed(_context.sha().calculateHash(data, offset, len).getData());
        }
    }

    /**
     * <p>May block up to 10 seconds.
     */
    public void loadSeed() {
        byte[] buf = new byte[1024];
        if (initSeed(buf)) setSeed(buf);
    }

    /**
     * <p>Save the current state as a new seed.
     */
    public void saveSeed() {
        byte[] buf = new byte[1024];
        nextBytes(buf);
        writeSeed(buf);
    }

    /** <p>File the seed is saved between runs. */
    private static final String SEEDFILE = "prngseed.rnd";

    /**
     * <p>Write the seed to the seed file.
     *
     * @param buf the seed bytes to store; a failure to write is ignored
     */
    public static final void writeSeed(byte[] buf) {
        File f = new File(I2PAppContext.getGlobalContext().getConfigDir(), SEEDFILE);
        try (FileOutputStream fos = new SecureFileOutputStream(f)) {
            fos.write(buf);
        } catch (IOException ioe) {
            // ignore
        }
    }

    /**
     * <p>May block up to 10 seconds.
     *
     * @param buf the buffer to receive the merged seed; its size bounds the amount read
     * @return true if any entropy source contributed, false if the buffer is still all zeros
     */
    public final boolean initSeed(byte[] buf) {
        boolean ok = false;

        final byte[] tbuf = new byte[buf.length];
        Thread t = new I2PThread(new SecureRandomInit(tbuf), "SecRandInit", true);
        t.start();
        try {
            t.join((long) 10 * 1000);
            synchronized (tbuf) {
                for (int i = 0; i < tbuf.length; i++) {
                    if (tbuf[i] != 0) {
                        ok = true;
                        break;
                    }
                }
                if (ok) System.arraycopy(tbuf, 0, buf, 0, buf.length);
                // See FortunaRandomSource constructor for fallback
                // else
            }
        } catch (InterruptedException ie) { /* ignored */ }

        // why urandom?  because /dev/random blocks
        if (!SystemVersion.isWindows()) ok = seedFromFile(new File("/dev/urandom"), buf) || ok;
        // we merge (XOR) in the data from /dev/urandom with our own seedfile
        File localFile = new File(_context.getConfigDir(), SEEDFILE);
        ok = seedFromFile(localFile, buf) || ok;
        return ok;
    }

    /**
     * <p>Thread to prevent hanging on init,
     * presumably due to /dev/random blocking,
     * which is common in VMs.
     *
     * @since 0.9.18
     */
    private static class SecureRandomInit implements Runnable {
        /** <p>Bytes read to seed the random. */
        private final byte[] buf;
        /** <p>How many bytes to read for the seed. */
        private static final int SZ = 64;

        /**
         * <p>Wraps the buffer that the background secure random seed is written into.
         *
         * @param buf the buffer to fill with secure random bytes
         */
        public SecureRandomInit(byte[] buf) {
            this.buf = buf;
        }

        /**
         * <p>Fill the buffer from the system secure random source.
         */
        @Override
        public void run() {
            byte[] buf2 = new byte[SZ];
            // do this 64 bytes at a time, so if system is low on entropy we will
            // hopefully get something before the timeout
            try {
                SecureRandom sr = SecureRandom.getInstance("SHA1PRNG");
                for (int i = 0; i < buf.length; i += SZ) {
                    sr.nextBytes(buf2);
                    synchronized (buf) {
                        System.arraycopy(buf2, 0, buf, i, Math.min(SZ, buf.length - i));
                    }
                }
            } catch (NoSuchAlgorithmException e) { /* ignored */ }
        }
    }

    /**
     * <p>XORs the seed into buf.
     *
     * @param f the seed file to read; its first {@code buf.length} bytes are XORed in
     * @param buf the buffer to XOR the seed bytes into
     * @return true if the file was read, even if it held fewer than {@code buf.length} bytes
     */
    private static final boolean seedFromFile(File f, byte[] buf) {
        if (f.exists()) {
            try (FileInputStream fis = new FileInputStream(f)) {
                int read = 0;
                byte[] tbuf = new byte[buf.length];
                while (read < buf.length) {
                    int curRead = fis.read(tbuf, read, tbuf.length - read);
                    if (curRead < 0) break;
                    read += curRead;
                }
                for (int i = 0; i < read; i++) buf[i] ^= tbuf[i];
                return true;
            } catch (IOException ioe) {
                // ignore
            }
        }
        return false;
    }
}
