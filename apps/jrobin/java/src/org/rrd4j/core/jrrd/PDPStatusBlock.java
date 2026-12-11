package org.rrd4j.core.jrrd;

/**
 * <p>Instances of this class model the primary data point status from an RRD file.
 *
 * @version $Revision: 1.1 $
 */
public class PDPStatusBlock {

    /** <p>Where the status block starts in the file. */
    private final long offset;
    /** <p>Size of the status block, in bytes. */
    private final long size;
    /** <p>the last reading from the data source */
    final String lastReading;
    /** <p>number of seconds of unknown data */
    final int unknownSeconds;
    /** <p>the current value of the primary data point */
    final double value;

    /** <p>Indexes the fields of a primary data point's status block. */
    private enum pdp_par_en {
        /** <p>Seconds of unknown data accumulated so far. */
        PDP_unkn_sec_cnt,
        /** <p>The consolidated value so far. */
        PDP_val
    }

    /**
     * <p>Reads a PDPStatusBlock from the header of an RRD file.
     *
     * @param file the RRD file to read from
     */
    PDPStatusBlock(RRDFile file) {

        offset = file.getFilePointer();
        lastReading = file.readString(Constants.LAST_DS_LEN);
        UnivalArray scratch = file.getUnivalArray(10);
        unknownSeconds = (int) scratch.getLong(pdp_par_en.PDP_unkn_sec_cnt);
        value = scratch.getDouble(pdp_par_en.PDP_val);

        size = file.getFilePointer() - offset;
    }

    /**
     * <p>Returns the last reading from the data source.
     *
     * @return the last reading from the data source.
     */
    public String getLastReading() {
        return lastReading;
    }

    /**
     * <p>Returns the current value of the primary data point.
     *
     * @return the current value of the primary data point.
     */
    public double getValue() {
        return value;
    }

    /**
     * <p>Returns the number of seconds of the current primary data point is unknown data.
     *
     * @return the number of seconds of the current primary data point is unknown data.
     */
    public int getUnknownSeconds() {
        return unknownSeconds;
    }

    /**
     * <p>Returns a summary the contents of this PDP status block.
     *
     * @return a summary of the information contained in this PDP status block.
     */
    public String toString() {

        StringBuilder sb = new StringBuilder("[PDPStatus: OFFSET=0x");

        sb.append(Long.toHexString(offset));
        sb.append(", SIZE=0x");
        sb.append(Long.toHexString(size));
        sb.append(", lastReading=");
        sb.append(lastReading);
        sb.append(", unknownSeconds=");
        sb.append(unknownSeconds);
        sb.append(", value=");
        sb.append(value);
        sb.append("]");

        return sb.toString();
    }
}
