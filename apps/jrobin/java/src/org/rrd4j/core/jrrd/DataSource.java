package org.rrd4j.core.jrrd;

import java.io.PrintStream;
import java.text.NumberFormat;
import java.util.Locale;

/**
 * <p>Instances of this class model a data source in an RRD file.
 *
 * @version $Revision: 1.1 $
 */
public class DataSource {

    /** <p>The jrrd parameter index of each data source field. */
    private enum ds_param_en {
        /** <p>The minimum heartbeat count parameter. */
        DS_mrhb_cnt,
        /** <p>The minimum value parameter. */
        DS_min_val,
        /** <p>The maximum value parameter. */
        DS_max_val,
        /** <p>The encoding type code parameter. */
        DS_cde
    }

    /** <p>Offset of this data source in the buffer. */
    private final long offset;
    /** <p>Size of this data source in the buffer. */
    private final long size;
    /** <p>The name of the data source. */
    private final String name;
    /** <p>The type of the data source. */
    private final DataSourceType type;
    /** <p>Longest allowed interval between updates. */
    private final int minimumHeartbeat;
    /** <p>Smallest valid value, NaN if there is none. */
    private final double minimum;
    /** <p>Largest valid value, NaN if there is none. */
    private final double maximum;
    /**
     * <p>Status block of the current primary data point, initialized during
     * database construction.
     */
    private PDPStatusBlock pdpStatusBlock;

    /**
     * <p>
     * Reads one datasource record from the RRD header: the fixed-width name, the type string, and
     * the ten-value parameter block carrying the minimum heartbeat and the value bounds. The
     * record's byte length is retained so the file pointer can be stepped over it afterwards.
     *
     * @param file the RRD file positioned at the start of a datasource record
     */
    DataSource(RRDFile file) {

        offset = file.getFilePointer();
        name = file.readString(Constants.DS_NAM_SIZE);
        // ROOT: the file holds ASCII keywords, and a default locale that folds an
        // ASCII letter outside ASCII ("min" to "MİN" in Turkish) fails the lookup.
        type = DataSourceType.valueOf(
                file.readString(Constants.DST_SIZE).toUpperCase(Locale.ROOT));

        UnivalArray par = file.getUnivalArray(10);
        minimumHeartbeat = (int) par.getLong(ds_param_en.DS_mrhb_cnt);
        minimum = par.getDouble(ds_param_en.DS_min_val);
        maximum = par.getDouble(ds_param_en.DS_max_val);
        size = file.getFilePointer() - offset;
    }

    /**
     * <p>Load PDP status block
     *
     * @param file the RRD file to read the primary data point status block from
     */
    void loadPDPStatusBlock(RRDFile file) {
        pdpStatusBlock = new PDPStatusBlock(file);
    }

    /**
     * <p>Returns the primary data point status block for this data source.
     *
     * @return the primary data point status block for this data source.
     */
    public PDPStatusBlock getPDPStatusBlock() {
        return pdpStatusBlock;
    }

    /**
     * <p>Returns the minimum required heartbeat for this data source.
     *
     * @return the minimum required heartbeat for this data source.
     */
    public int getMinimumHeartbeat() {
        return minimumHeartbeat;
    }

    /**
     * <p>Returns the minimum value input to this data source can have.
     *
     * @return the minimum value input to this data source can have.
     */
    public double getMinimum() {
        return minimum;
    }

    /**
     * <p>Returns the type this data source is.
     *
     * @return the type this data source is.
     * @see DataSourceType
     */
    public DataSourceType getType() {
        return type;
    }

    /**
     * <p>Returns the maximum value input to this data source can have.
     *
     * @return the maximum value input to this data source can have.
     */
    public double getMaximum() {
        return maximum;
    }

    /**
     * <p>Returns the name of this data source.
     *
     * @return the name of this data source.
     */
    public String getName() {
        return name;
    }

    /**
     * <p>Print info
     *
     * @param s the stream the ds[...] properties are written to
     * @param numberFormat the formatter used for the min and max values
     */
    void printInfo(PrintStream s, NumberFormat numberFormat) {

        StringBuilder sb = new StringBuilder("ds[");

        sb.append(name);
        s.print(sb);
        s.print("].type = \"");
        s.print(type);
        s.println("\"");
        s.print(sb);
        s.print("].minimal_heartbeat = ");
        s.println(minimumHeartbeat);
        s.print(sb);
        s.print("].min = ");
        s.println(Double.isNaN(minimum) ? "NaN" : numberFormat.format(minimum));
        s.print(sb);
        s.print("].max = ");
        s.println(Double.isNaN(maximum) ? "NaN" : numberFormat.format(maximum));
        s.print(sb);
        s.print("].last_ds = ");
        s.println(pdpStatusBlock.lastReading);
        s.print(sb);
        s.print("].value = ");

        double value = pdpStatusBlock.value;

        s.println(Double.isNaN(value) ? "NaN" : numberFormat.format(value));
        s.print(sb);
        s.print("].unknown_sec = ");
        s.println(pdpStatusBlock.unknownSeconds);
    }

    /**
     * <p>Output XML
     *
     * @param s the stream the XML form of this data source is written to
     */
    void toXml(PrintStream s) {

        s.println("\t<ds>");
        s.print("\t\t<name> ");
        s.print(name);
        s.println(" </name>");
        s.print("\t\t<type> ");
        s.print(type);
        s.println(" </type>");
        s.print("\t\t<minimal_heartbeat> ");
        s.print(minimumHeartbeat);
        s.println(" </minimal_heartbeat>");
        s.print("\t\t<min> ");
        s.print(minimum);
        s.println(" </min>");
        s.print("\t\t<max> ");
        s.print(maximum);
        s.println(" </max>");
        s.println();
        s.println("\t\t<!-- PDP Status -->");
        s.print("\t\t<last_ds> ");
        s.print(pdpStatusBlock.lastReading);
        s.println(" </last_ds>");
        s.print("\t\t<value> ");
        s.print(pdpStatusBlock.value);
        s.println(" </value>");
        s.print("\t\t<unknown_sec> ");
        s.print(pdpStatusBlock.unknownSeconds);
        s.println(" </unknown_sec>");
        s.println("\t</ds>");
        s.println();
    }

    /**
     * <p>Returns a summary the contents of this data source.
     *
     * @return a summary of the information contained in this data source.
     */
    public String toString() {

        StringBuilder sb = new StringBuilder("[DataSource: OFFSET=0x");

        sb.append(Long.toHexString(offset));
        sb.append(", SIZE=0x");
        sb.append(Long.toHexString(size));
        sb.append(", name=");
        sb.append(name);
        sb.append(", type=");
        sb.append(type.toString());
        sb.append(", minHeartbeat=");
        sb.append(minimumHeartbeat);
        sb.append(", min=");
        sb.append(minimum);
        sb.append(", max=");
        sb.append(maximum);
        sb.append("]");
        sb.append("\n\t\t");
        sb.append(pdpStatusBlock.toString());

        return sb.toString();
    }
}
