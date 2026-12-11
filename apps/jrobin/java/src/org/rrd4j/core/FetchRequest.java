package org.rrd4j.core;

import java.io.IOException;
import java.util.Set;
import org.rrd4j.ConsolFun;

/**
 * <p>Class to represent fetch request. For the complete explanation of all fetch parameters consult
 * RRDTool's <a href="http://oss.oetiker.ch/rrdtool/doc/rrdfetch.en.html" target="man">rrdfetch man
 * page</a>.
 *
 * <p>You cannot create <code>FetchRequest</code> directly (no public constructor is provided). Use
 * {@link org.rrd4j.core.RrdDb#createFetchRequest(ConsolFun, long, long, long) createFetchRequest()}
 * method of your {@link org.rrd4j.core.RrdDb RrdDb} object.
 *
 */
public class FetchRequest {
    /** <p>The database being read. */
    private final RrdDb parentDb;
    /** <p>Consolidation function to read with. */
    private final ConsolFun consolFun;
    /** <p>First time to fetch. */
    private final long fetchStart;
    /** <p>Last time to fetch. */
    private final long fetchEnd;
    /** <p>Spacing between fetched values, in seconds. */
    private final long resolution;
    /** <p>Data sources to fetch, all if empty. */
    private String[] filter;

    /**
     * <p>Create a fetch request covering the given time range.
     *
     * @param parentDb the parent RrdDb
     * @param consolFun the consolidation function
     * @param fetchStart the start timestamp
     * @param fetchEnd the end timestamp
     * @param resolution the archive resolution to fetch from
     */
    FetchRequest(
            RrdDb parentDb, ConsolFun consolFun, long fetchStart, long fetchEnd, long resolution) {
        if (consolFun == null) {
            throw new IllegalArgumentException("Null consolidation function in fetch request");
        }
        if (fetchStart < 0) {
            throw new IllegalArgumentException(
                    "Invalid start time in fetch request: " + fetchStart);
        }
        if (fetchEnd < 0) {
            throw new IllegalArgumentException("Invalid end time in fetch request: " + fetchEnd);
        }
        if (fetchStart > fetchEnd) {
            throw new IllegalArgumentException(
                    "Invalid start/end time in fetch request: " + fetchStart + " > " + fetchEnd);
        }
        if (resolution <= 0) {
            throw new IllegalArgumentException(
                    "Invalid resolution in fetch request: " + resolution);
        }

        this.parentDb = parentDb;
        this.consolFun = consolFun;
        this.fetchStart = fetchStart;
        this.fetchEnd = fetchEnd;
        this.resolution = resolution;
    }

    /**
     * <p>Sets request filter in order to fetch data only for the specified array of datasources
     * (datasource names). If not set (or set to null), fetched data will contain values of all
     * datasources defined in the corresponding RRD. To fetch data only from selected datasources,
     * specify an array of datasource names as method argument.
     *
     * @param filter Array of datasources (datasource names) to fetch data from.
     */
    public void setFilter(String... filter) {
        this.filter = filter;
    }

    /**
     * <p>Sets request filter in order to fetch data only for the specified set of datasources
     * (datasource names). If the filter is not set (or set to null), fetched data will contain
     * values of all datasources defined in the corresponding RRD. To fetch data only from selected
     * datasources, specify a set of datasource names as method argument.
     *
     * @param filter Set of datasource names to fetch data for.
     */
    public void setFilter(Set<String> filter) {
        this.filter = filter.toArray(new String[0]);
    }

    /**
     * <p>
     * Sets request filter in order to fetch data only for a single datasource (datasource name). If
     * not set (or set to null), fetched data will contain values of all datasources defined in the
     * corresponding RRD. To fetch data for a single datasource only, specify an array of datasource
     * names as method argument.
     *
     * @param filter A single datasource (datasource name) to fetch data from.
     */
    public void setFilter(String filter) {
        this.filter = (filter == null) ? null : (new String[] {filter});
    }

    /**
     * <p>Returns request filter. See {@link #setFilter(String...) setFilter()} for complete
     * explanation.
     *
     * @return Request filter (array of datasource names), null if not set.
     */
    public String[] getFilter() {
        return filter;
    }

    /**
     * <p>Returns consolidation function to be used during the fetch process.
     *
     * @return the ConsolFun used to consolidate fetched archive rows, never
     *         null as the constructor rejects one
     */
    public ConsolFun getConsolFun() {
        return consolFun;
    }

    /**
     * <p>Returns starting timestamp to be used for the fetch request.
     *
     * @return Starting timestamp in seconds.
     */
    public long getFetchStart() {
        return fetchStart;
    }

    /**
     * <p>Returns ending timestamp to be used for the fetch request.
     *
     * @return Ending timestamp in seconds.
     */
    public long getFetchEnd() {
        return fetchEnd;
    }

    /**
     * <p>Returns fetch resolution to be used for the fetch request.
     *
     * @return Fetch resolution in seconds.
     */
    public long getResolution() {
        return resolution;
    }

    /**
     * <p>Dumps the content of fetch request using the syntax of RRDTool's fetch command.
     *
     * @return Fetch request dump.
     */
    public String dump() {
        return "fetch \""
                + parentDb.getRrdBackend().getPath()
                + "\" "
                + consolFun
                + " --start "
                + fetchStart
                + " --end "
                + fetchEnd
                + (resolution > 1 ? " --resolution " + resolution : "");
    }

    /**
     * <p>Render this request as the equivalent rrdtool fetch command.
     *
     * @return the rrdtool command string
     */
    String getRrdToolCommand() {
        return dump();
    }

    /**
     * <p>
     * Returns data from the underlying RRD and puts it in a single {@link org.rrd4j.core.FetchData
     * FetchData} object.
     *
     * @return FetchData object filled with timestamps and datasource values.
     * @throws java.io.IOException Thrown in case of I/O error.
     */
    public FetchData fetchData() throws IOException {
        return parentDb.fetchData(this);
    }

    /**
     * <p>Returns the underlying RrdDb object.
     *
     * @return RrdDb object used to create this FetchRequest object.
     */
    public RrdDb getParentDb() {
        return parentDb;
    }
}
