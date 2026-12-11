package org.rrd4j.core;

import java.io.IOException;

/**
 * <p>Class to represent RRD header. Header information is mainly static (once set, it cannot be
 * changed), with the exception of last update time (this value is changed whenever RRD gets
 * updated).
 *
 * <p>Normally, you don't need to manipulate the Header object directly - Rrd4j framework does it
 * for you.
 *
 * <p>This header contains metadata about the RRD file.
 *
 */
public class Header implements RrdUpdater<Header> {
    /** <p>Length of the RRD signature string. */
    static final int SIGNATURE_LENGTH = 5;

    /** <p>RRD4J signature string used to identify RRD4J files. */
    static final String SIGNATURE = "RRD4J";

    /** <p>Default signature string for RRD files created by RRD4J. */
    static final String DEFAULT_SIGNATURE = "RRD4J, version 0.1";

    /** <p>Version identifier for RRDTool version 1 compatibility. */
    static final String RRDTOOL_VERSION1 = "0001";

    /** <p>Version identifier for RRDTool version 3 compatibility. */
    static final String RRDTOOL_VERSION3 = "0003";

    /** <p>The RRD file versions this library can read. */
    private static final String[] VERSIONS = {"version 0.1", "version 0.2"};

    /** <p>The database whose header this is. */
    private final RrdDb parentDb;
    /** <p>Index into VERSIONS, -1 until read. */
    private int version = -1;

    /** <p>The file's signature text. */
    private final RrdString<Header> signature;
    /** <p>Base time step of the file, in seconds. */
    private final RrdLong<Header> step;
    /** <p>Number of data sources in the file. */
    private final RrdInt<Header> dsCount;
    /** <p>Number of archives in the file. */
    private final RrdInt<Header> arcCount;
    /** <p>Time of the most recent update, in epoch seconds. */
    private final RrdLong<Header> lastUpdateTime;

    /**
     * <p>Construct a header from a definition, taking the version, step, arc and archive
     * counts and start time from it. A null definition leaves the fields unset.
     *
     * @param parentDb the database this header belongs to
     * @param rrdDef the definition supplying the initial values, or null to leave them unset
     * @throws IOException never thrown, declared for signature compatibility
     */
    Header(RrdDb parentDb, RrdDef rrdDef) throws IOException {
        this.parentDb = parentDb;

        String initSignature;
        if (rrdDef != null) {
            version = rrdDef.getVersion();
            initSignature = SIGNATURE + ", " + VERSIONS[version - 1];
        } else {
            initSignature = DEFAULT_SIGNATURE;
        }

        signature = new RrdString<>(this); // NOT constant, may be cached
        step = new RrdLong<>(this, true); // constant, may be cached
        dsCount = new RrdInt<>(this, true); // constant, may be cached
        arcCount = new RrdInt<>(this, true); // constant, may be cached
        lastUpdateTime = new RrdLong<>(this);

        if (rrdDef != null) {
            signature.set(initSignature);
            step.set(rrdDef.getStep());
            dsCount.set(rrdDef.getDsCount());
            arcCount.set(rrdDef.getArcCount());
            lastUpdateTime.set(rrdDef.getStartTime());
        }
    }

    /**
     * <p>Construct a header from an imported RRDtool file, mapping its version string
     * onto the RRD4J version number.
     *
     * @param parentDb the database this header belongs to
     * @param reader the importer positioned at the header of a foreign RRD file
     * @throws IllegalArgumentException if the imported version is not one this reader supports
     * @throws IOException if the underlying backend cannot be read
     */
    Header(RrdDb parentDb, DataImporter reader) throws IOException {
        this(parentDb, (RrdDef) null);
        String importVersion = reader.getVersion();
        switch (importVersion) {
            case RRDTOOL_VERSION1:
                version = 1;
                break;
            case RRDTOOL_VERSION3:
                version = 2;
                break;
            default:
                throw new IllegalArgumentException("Could not get version " + version);
        }
        signature.set(SIGNATURE + ", " + VERSIONS[version - 1]);
        step.set(reader.getStep());
        dsCount.set(reader.getDsCount());
        arcCount.set(reader.getArcCount());
        lastUpdateTime.set(reader.getLastUpdateTime());
    }

    /**
     * <p>Returns RRD signature. Initially, the returned string will be of the form <b><i>Rrd4j,
     * version x.x</i></b>.
     *
     * @return the RRD signature, identifying the file as RRD4J and its version
     * @throws java.io.IOException if the signature cannot be read from the backend
     */
    public String getSignature() throws IOException {
        return signature.get();
    }

    /**
     * <p>Reads the info string following the signature prefix.
     * @return the info string (everything after the signature prefix)
     * @throws java.io.IOException if an I/O error occurs
     */
    public String getInfo() throws IOException {
        return getSignature().substring(SIGNATURE_LENGTH);
    }

    /**
     * <p>Override the info portion of the RRD signature.
     *
     * @param info the new info string, or null/empty to clear it
     * @throws java.io.IOException if an I/O error occurs
     */
    public void setInfo(String info) throws IOException {
        if (info != null && info.length() > 0) {
            signature.set(SIGNATURE + info);
        } else {
            signature.set(SIGNATURE);
        }
    }

    /**
     * <p>Returns the last update time of the RRD.
     *
     * @return Timestamp (Unix epoch, no milliseconds) corresponding to the last update time.
     * @throws java.io.IOException Thrown in case of I/O error
     */
    public long getLastUpdateTime() throws IOException {
        return lastUpdateTime.get();
    }

    /**
     * <p>Returns primary RRD time step.
     *
     * @return Primary time step in seconds
     * @throws java.io.IOException Thrown in case of I/O error
     */
    public long getStep() throws IOException {
        return step.get();
    }

    /**
     * <p>Returns the number of datasources defined in the RRD.
     *
     * @return Number of datasources defined
     * @throws java.io.IOException Thrown in case of I/O error
     */
    public int getDsCount() throws IOException {
        return dsCount.get();
    }

    /**
     * <p>Returns the number of archives defined in the RRD.
     *
     * @return Number of archives defined
     * @throws java.io.IOException Thrown in case of I/O error
     */
    public int getArcCount() throws IOException {
        return arcCount.get();
    }

    /**
     * <p>Sets the last update time of the RRD.
     *
     * @param lastUpdateTime the last update time (Unix epoch)
     * @throws java.io.IOException if an I/O error occurs
     */
    void setLastUpdateTime(long lastUpdateTime) throws IOException {
        this.lastUpdateTime.set(lastUpdateTime);
    }

    /**
     * <p>Returns a string representation of the header information.
     *
     * @return a string containing header information
     * @throws java.io.IOException if an I/O error occurs
     */
    String dump() throws IOException {
        return "== HEADER ==\n"
                + "signature:"
                + getSignature()
                + " lastUpdateTime:"
                + getLastUpdateTime()
                + " step:"
                + getStep()
                + " dsCount:"
                + getDsCount()
                + " arcCount:"
                + getArcCount()
                + "\n";
    }

    /**
     * <p>Appends header information to XML writer.
     *
     * @param writer the XML writer to append to
     * @throws java.io.IOException if an I/O error occurs
     */
    void appendXml(XmlWriter writer) throws IOException {
        writer.writeComment(signature.get());
        writer.writeTag("version", RRDTOOL_VERSION3);
        writer.writeComment("Seconds");
        writer.writeTag("step", step.get());
        writer.writeComment(lastUpdateTime.get());
        writer.writeTag("lastupdate", lastUpdateTime.get());
    }

    /**
     * <p>Copies object's internal state to another Header object.
     */
    public void copyStateTo(Header header) throws IOException {
        header.lastUpdateTime.set(lastUpdateTime.get());
    }

    /**
     * <p>
     * Returns the underlying storage (backend) object which actually performs all I/O operations.
     *
     * @return I/O backend object
     */
    public RrdBackend getRrdBackend() {
        return parentDb.getRrdBackend();
    }

    /**
     * <p>Return the RRD version.
     *
     * @return the RRD version number, 1 or 2
     * @throws java.io.IOException if the signature cannot be read from the backend to determine it
     */
    public int getVersion() throws IOException {
        if (version < 0) {
            for (int i = 0; i < VERSIONS.length; i++) {
                if (signature.get().endsWith(VERSIONS[i])) {
                    version = i + 1;
                    break;
                }
            }
        }
        return version;
    }

    /**
     * <p>True if the header matches RRD4J or JRobin format.
     * @return true if the signature starts with RRD4J or JR, false on read errors
     */
    boolean isRrd4jHeader() {
        try {
            return signature.get().startsWith(SIGNATURE)
                    || signature.get().startsWith("JR"); // backwards compatible with JRobin
        } catch (IOException ioe) {
            return false;
        }
    }

    /**
     * <p>InvalidRrdException if the header is not a valid RRD4J/RRD file.
     * @throws InvalidRrdException if the header is not a valid RRD4J/RRD file
     */
    void validateHeader() throws IOException {
        if (!isRrd4jHeader()) {
            throw new InvalidRrdException(
                    "Invalid file header. File ["
                            + parentDb.getCanonicalPath()
                            + "] is not a RRD4J RRD file");
        }
    }

    /**
     * <p>Required to implement RrdUpdater interface. You should never call this method directly.
     *
     * @return the allocator owning the canonical numeric representation of this header's values
     */
    public RrdAllocator getRrdAllocator() {
        return parentDb.getRrdAllocator();
    }
}
