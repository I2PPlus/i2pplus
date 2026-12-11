package org.rrd4j.core;

import java.io.File;
import java.io.IOException;
import java.util.Locale;
import org.rrd4j.ConsolFun;
import org.rrd4j.DsType;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/**
 * <p>Reader for importing RRD data from XML format.
 *
 * <p>This class extends DataImporter to provide functionality for reading RRD definitions and data
 * from XML files. It parses the XML structure and provides methods to access various RRD components
 * like datasources, archives, and their properties.
 */
class XmlReader extends DataImporter {

    /** <p>The document's root element. */
    private final Element root;
    /** <p>The data source elements. */
    private final Node[] dsNodes;
    /** <p>The archive elements. */
    private final Node[] arcNodes;

    /**
     * <p>Creates an XmlReader for the specified XML file.
     *
     * @param xmlFilePath the path to the XML file to read
     * @throws java.io.IOException if an I/O error occurs while reading the file
     */
    XmlReader(String xmlFilePath) throws IOException {
        root = Util.Xml.getRootElement(new File(xmlFilePath));
        dsNodes = Util.Xml.getChildNodes(root, "ds");
        arcNodes = Util.Xml.getChildNodes(root, "rra");
    }

    /**
     * <p>Gets the RRD version from the XML file.
     *
     * @return the version string
     */
    public String getVersion() {
        return Util.Xml.getChildValue(root, "version");
    }

    /**
     * <p>Gets the last update time from the XML file.
     *
     * @return the last update time as Unix timestamp
     */
    public long getLastUpdateTime() {
        return Util.Xml.getChildValueAsLong(root, "lastupdate");
    }

    /**
     * <p>Gets the step interval from the XML file.
     *
     * @return the step interval in seconds
     */
    public long getStep() {
        return Util.Xml.getChildValueAsLong(root, "step");
    }

    public int getDsCount() {
        return dsNodes.length;
    }

    public int getArcCount() {
        return arcNodes.length;
    }

    public String getDsName(int dsIndex) {
        return Util.Xml.getChildValue(dsNodes[dsIndex], "name");
    }

    @Override
    public DsType getDsType(int dsIndex) {
        String dsTypeName = Util.Xml.getChildValue(dsNodes[dsIndex], "type");
        return DsType.valueOf(dsTypeName.toUpperCase(Locale.ENGLISH));
    }

    public long getHeartbeat(int dsIndex) {
        return Util.Xml.getChildValueAsLong(dsNodes[dsIndex], "minimal_heartbeat");
    }

    public double getMinValue(int dsIndex) {
        return Util.Xml.getChildValueAsDouble(dsNodes[dsIndex], "min");
    }

    public double getMaxValue(int dsIndex) {
        return Util.Xml.getChildValueAsDouble(dsNodes[dsIndex], "max");
    }

    public double getLastValue(int dsIndex) {
        return Util.Xml.getChildValueAsDouble(dsNodes[dsIndex], "last_ds");
    }

    public double getAccumValue(int dsIndex) {
        return Util.Xml.getChildValueAsDouble(dsNodes[dsIndex], "value");
    }

    public long getNanSeconds(int dsIndex) {
        return Util.Xml.getChildValueAsLong(dsNodes[dsIndex], "unknown_sec");
    }

    public ConsolFun getConsolFun(int arcIndex) {
        return ConsolFun.valueOf(Util.Xml.getChildValue(arcNodes[arcIndex], "cf"));
    }

    public double getXff(int arcIndex) {
        Node arc = arcNodes[arcIndex];
        Node[] params = Util.Xml.getChildNodes(arc, "params");
        // RRD4J xml, xff is in the archive definition
        if (params.length == 0) {
            return Util.Xml.getChildValueAsDouble(arc, "xff");
        }
        // RRDTool xml, xff is in the archive definition
        else {
            return Util.Xml.getChildValueAsDouble(params[0], "xff");
        }
    }

    public int getSteps(int arcIndex) {
        return Util.Xml.getChildValueAsInt(arcNodes[arcIndex], "pdp_per_row");
    }

    public double getStateAccumValue(int arcIndex, int dsIndex) {
        Node cdpNode = Util.Xml.getFirstChildNode(arcNodes[arcIndex], "cdp_prep");
        Node[] dsNodes = Util.Xml.getChildNodes(cdpNode, "ds");
        return Util.Xml.getChildValueAsDouble(dsNodes[dsIndex], "value");
    }

    public int getStateNanSteps(int arcIndex, int dsIndex) {
        Node cdpNode = Util.Xml.getFirstChildNode(arcNodes[arcIndex], "cdp_prep");
        Node[] dsNodes = Util.Xml.getChildNodes(cdpNode, "ds");
        return Util.Xml.getChildValueAsInt(dsNodes[dsIndex], "unknown_datapoints");
    }

    public int getRows(int arcIndex) {
        Node dbNode = Util.Xml.getFirstChildNode(arcNodes[arcIndex], "database");
        Node[] rows = Util.Xml.getChildNodes(dbNode, "row");
        return rows.length;
    }

    public double[] getValues(int arcIndex, int dsIndex) {
        Node dbNode = Util.Xml.getFirstChildNode(arcNodes[arcIndex], "database");
        Node[] rows = Util.Xml.getChildNodes(dbNode, "row");
        double[] values = new double[rows.length];
        for (int i = 0; i < rows.length; i++) {
            Node[] vNodes = Util.Xml.getChildNodes(rows[i], "v");
            Node vNode = vNodes[dsIndex];
            values[i] = Util.parseDouble(vNode.getFirstChild().getNodeValue().trim());
        }
        return values;
    }
}
