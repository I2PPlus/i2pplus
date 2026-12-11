package org.rrd4j.core.jrrd;

import java.io.PrintStream;

/**
 * <p>Instances of this class model the consolidation data point status from an RRD file.
 *
 * @version $Revision: 1.1 $
 */
public class CDPStatusBlock {

    /** <p>The jrrd parameter index of each consolidated data point field. */
    private enum cdp_par_en {
        /** <p>The current consolidated value. */
        CDP_val,
        /** <p>The count of unknown primary data points. */
        CDP_unkn_pdp_cnt,
        /** <p>The current heart beat wire intercept. */
        CDP_hw_intercept,
        /** <p>The previous heart beat wire intercept. */
        CDP_hw_last_intercept,
        /** <p>The current heart beat wire slope. */
        CDP_hw_slope,
        /** <p>The previous heart beat wire slope. */
        CDP_hw_last_slope,
        /** <p>The count of unknown values. */
        CDP_null_count,
        /** <p>The previous count of unknown values. */
        CDP_last_null_count,
        /** <p>The primary consolidated value. */
        CDP_primary_val,
        /** <p>The secondary consolidated value. */
        CDP_secondary_val
    }

    /** <p>Byte offset within file */
    final long offset;

    /** <p>Size of block in bytes */
    final long size;

    /** <p>Number of unknown datapoints */
    final int unknownDatapoints;
    /** <p>Value of this consolidated data point */
    final double value;

    /** <p>Secondary value */
    final double secondary_value;
    /** <p>Primary value */
    final double primary_value;

    /**
     * <p>Constructs a CDP status block by reading from an RRD file.
     *
     * @param file the RRD file to read from
     */
    CDPStatusBlock(RRDFile file) {
        // Should read MAX_CDP_PAR_EN = 10
        // Size should be 0x50
        offset = file.getFilePointer();
        UnivalArray scratch = file.getUnivalArray(10);
        value = scratch.getDouble(cdp_par_en.CDP_val);
        unknownDatapoints = (int) scratch.getDouble(cdp_par_en.CDP_unkn_pdp_cnt);
        primary_value = scratch.getDouble(cdp_par_en.CDP_primary_val);
        secondary_value = scratch.getDouble(cdp_par_en.CDP_secondary_val);

        size = file.getFilePointer() - offset;
    }

    /**
     * <p>Returns the number of unknown primary data points that were integrated.
     *
     * @return the number of unknown primary data points that were integrated.
     */
    public int getUnknownDatapoints() {
        return unknownDatapoints;
    }

    /**
     * <p>Returns the value of this consolidated data point.
     *
     * @return the value of this consolidated data point.
     */
    public double getValue() {
        return value;
    }

    /**
     * <p>Writes the CDP status block as XML to the given print stream.
     *
     * @param s the print stream to write to
     */
    void toXml(PrintStream s) {
        s.print("\t\t\t<ds><value> ");
        s.print(value);
        s.print(" </value>  <unknown_datapoints> ");
        s.print(unknownDatapoints);
        s.println(" </unknown_datapoints></ds>");
    }

    /**
     * <p>Returns a summary the contents of this CDP status block.
     *
     * @return a summary of the information contained in the CDP status block.
     */
    public String toString() {

        StringBuilder sb = new StringBuilder("[CDPStatusBlock: OFFSET=0x");

        sb.append(Long.toHexString(offset));
        sb.append(", SIZE=0x");
        sb.append(Long.toHexString(size));
        sb.append(", unknownDatapoints=");
        sb.append(unknownDatapoints);
        sb.append(", value=");
        sb.append(value);
        sb.append(", primaryValue=");
        sb.append(primary_value);
        sb.append(", secondaryValue=");
        sb.append(secondary_value);
        sb.append("]");

        return sb.toString();
    }
}
