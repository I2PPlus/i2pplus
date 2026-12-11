package org.rrd4j.core;

import java.io.IOException;

/**
 * <p>
 * Class to represent internal RRD archive state for a single datasource. Objects of this class are
 * never manipulated directly, it's up to Rrd4j to manage internal archive states.
 *
 */
public class ArcState implements RrdUpdater<ArcState> {
    /** <p>The archive this state belongs to. */
    private final Archive parentArc;

    /** <p>Running total of the consolidated values. */
    private final RrdDouble<ArcState> accumValue;
    /** <p>Steps that were never updated. */
    private final RrdLong<ArcState> nanSteps;

    /**
     * <p>Owning archive.
     * @param parentArc the owning archive
     * @param shouldInitialize whether to initialize accumulator and NaN steps
     * @throws IOException if an I/O error occurs
     */
    ArcState(Archive parentArc, boolean shouldInitialize) throws IOException {
        this.parentArc = parentArc;
        accumValue = new RrdDouble<>(this);
        nanSteps = new RrdLong<>(this);
        if (shouldInitialize) {
            Header header = parentArc.getParentDb().getHeader();
            long step = header.getStep();
            long lastUpdateTime = header.getLastUpdateTime();
            long arcStep = parentArc.getArcStep();
            long initNanSteps =
                    (Util.normalize(lastUpdateTime, step) - Util.normalize(lastUpdateTime, arcStep))
                            / step;
            accumValue.set(Double.NaN);
            nanSteps.set(initNanSteps);
        }
    }

    /**
     * <p>Dump state as a string.
     *
     * @return dump string
     * @throws IOException if an I/O error occurs
     */
    String dump() throws IOException {
        return "accumValue:" + accumValue.get() + " nanSteps:" + nanSteps.get() + "\n";
    }

    /**
     * <p>Set the NaN steps count.
     *
     * @param value the value to set
     * @throws IOException if an I/O error occurs
     */
    void setNanSteps(long value) throws IOException {
        nanSteps.set(value);
    }

    /**
     * <p>Returns the number of currently accumulated NaN steps.
     *
     * @return Number of currently accumulated NaN steps.
     * @throws java.io.IOException Thrown in case of I/O error
     */
    public long getNanSteps() throws IOException {
        return nanSteps.get();
    }

    /**
     * <p>Set the accumulated value.
     *
     * @param value the value to set
     * @throws IOException if an I/O error occurs
     */
    void setAccumValue(double value) throws IOException {
        accumValue.set(value);
    }

    /**
     * <p>Returns the value accumulated so far.
     *
     * @return Accumulated value
     * @throws java.io.IOException Thrown in case of I/O error
     */
    public double getAccumValue() throws IOException {
        return accumValue.get();
    }

    /**
     * <p>Returns the Archive object to which this ArcState object belongs.
     *
     * @return Parent Archive object.
     */
    public Archive getParent() {
        return parentArc;
    }

    /**
     * <p>Append XML representation.
     *
     * @param writer the XML writer
     * @throws IOException if an I/O error occurs
     */
    void appendXml(XmlWriter writer) throws IOException {
        writer.startTag("ds");
        writer.writeTag("value", accumValue.get());
        writer.writeTag("unknown_datapoints", nanSteps.get());
        writer.closeTag(); // ds
    }

    /**
     * <p>Copies object's internal state to another ArcState object.
     */
    public void copyStateTo(ArcState arcState) throws IOException {
        arcState.accumValue.set(accumValue.get());
        arcState.nanSteps.set(nanSteps.get());
    }

    /**
     * <p>
     * Returns the underlying storage (backend) object which actually performs all I/O operations.
     *
     * @return I/O backend object
     */
    public RrdBackend getRrdBackend() {
        return parentArc.getRrdBackend();
    }

    /**
     * <p>Required to implement RrdUpdater interface. You should never call this method directly.
     *
     * @return Allocator object
     */
    public RrdAllocator getRrdAllocator() {
        return parentArc.getRrdAllocator();
    }
}
