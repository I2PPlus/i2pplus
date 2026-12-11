package org.rrd4j.core.jrrd;

import java.io.IOException;
import org.rrd4j.core.InvalidRrdException;

/**
 * <p>Instances of this class model the header section of an RRD file.
 *
 * @version $Revision: 1.1 $
 */
public class Header implements Constants {

    /** <p>Value marking a file written with floats. */
    private static final double FLOAT_COOKIE = 8.642135E130;
    /** <p>Start of the header within the buffer. */
    private static final long offset = 0;
    /** <p>Size of the header in bytes. */
    private final long size;
    /** <p>the database version string */
    final String version;
    /** <p>the database version as integer */
    private final int iVersion;

    /** <p>Number of data sources */
    final int dsCount;

    /** <p>Number of archives within file */
    final int rraCount;

    /** <p>Primary data point step */
    final int pdpStep;

    /**
     * <p>Constructs a Header from the RRD file.
     *
     * @param file the RRD file to read from
     * @throws IOException if the RRD file cannot be read
     */
    Header(RRDFile file) throws IOException {

        if (!file.readString(4).equals(COOKIE)) {
            throw new InvalidRrdException("Invalid COOKIE");
        }
        version = file.readString(5);
        try {
            iVersion = Integer.parseInt(version);
        } catch (NumberFormatException e) {
            throw new RuntimeException("Unsupported RRD version (" + version + ")");
        }
        if (iVersion > MAX_SUPPORTED_VERSION) {
            throw new RuntimeException("Unsupported RRD version (" + version + ")");
        }

        file.align();

        // Consume the FLOAT_COOKIE
        double cookie = file.readDouble();
        if (cookie != FLOAT_COOKIE) {
            throw new RuntimeException("This RRD was created on another architecture");
        }

        dsCount = file.readLong();
        rraCount = file.readLong();
        pdpStep = file.readLong();

        // Skip rest of stat_head_t.par
        @SuppressWarnings("unused")
        UnivalArray par = file.getUnivalArray(10);

        size = file.getFilePointer() - offset;
    }

    /**
     * <p>Returns the version of the database.
     *
     * @return the version of the database.
     */
    public String getVersion() {
        return version;
    }

    /**
     * <p>Returns the version of the database as an integer.
     *
     * @return the version of the database.
     */
    public int getVersionAsInt() {
        return iVersion;
    }

    /**
     * <p>Returns the number of <code>DataSource</code>s in the database.
     *
     * @return the number of <code>DataSource</code>s in the database.
     */
    public int getDSCount() {
        return dsCount;
    }

    /**
     * <p>Returns the number of <code>Archive</code>s in the database.
     *
     * @return the number of <code>Archive</code>s in the database.
     */
    public int getRRACount() {
        return rraCount;
    }

    /**
     * <p>Returns the primary data point interval in seconds.
     *
     * @return the primary data point interval in seconds.
     */
    public int getPDPStep() {
        return pdpStep;
    }

    /**
     * <p>Returns a summary the contents of this header.
     *
     * @return a summary of the information contained in this header.
     */
    public String toString() {

        StringBuilder sb = new StringBuilder("[Header: OFFSET=0x00, SIZE=0x");

        sb.append(Long.toHexString(size));
        sb.append(", version=");
        sb.append(version);
        sb.append(", dsCount=");
        sb.append(dsCount);
        sb.append(", rraCount=");
        sb.append(rraCount);
        sb.append(", pdpStep=");
        sb.append(pdpStep);
        sb.append("]");

        return sb.toString();
    }
}
