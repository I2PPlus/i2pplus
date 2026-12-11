package gnu.crypto.prng;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import net.i2p.data.DataHelper;

/**
 * <p>Simple /dev/random reader.
 *
 * @since 0.9.58
 */
class DevRandom implements IRandomStandalone {

    /** <p>Creates a reader for /dev/random. */
    DevRandom() {}

    /** <p>Path of the device the entropy is read from. */
    private static final String F = "/dev/random";
    /** <p>The device file, opened for each read. */
    private final File file = new File(F);

    /**
     * <p>Check if /dev/random is available.
     * @return true if /dev/random can be read
     * @since 0.9.66
     */
    public static boolean isSupported() {
        return (new File(F)).canRead();
    }

    @Override
    public String name() { return F; }

    public void init(Map<String, byte[]> attributes) {
        if (!isSupported()) {
            throw new IllegalStateException("Cannot open " + F);
        }
    }

    public byte nextByte() {
        throw new IllegalStateException("unsupported");
    }

    public void nextBytes(byte[] out) throws IllegalStateException {
        nextBytes(out, 0, out.length);
    }

    public void nextBytes(byte[] out, int offset, int length) throws IllegalStateException {
        InputStream in = null;
        try {
            in = new FileInputStream(file);
            DataHelper.read(in, out, offset, length);
        } catch (IOException ioe) {
            throw new IllegalStateException("Read failed " + F, ioe);
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ioe2) {
                     // Log warning but don't throw - we're already in an exception state
                    System.err.println("Warning: Failed to close " + F + ": " + ioe2.getMessage());
                }
            }
        }
    }

    @Override
    public void addRandomByte(byte b) {}
    public void addRandomBytes(byte[] in) {}
    public void addRandomBytes(byte[] in, int offset, int length) {}

    @Override
    public Object clone() throws CloneNotSupportedException { return super.clone(); }
}
