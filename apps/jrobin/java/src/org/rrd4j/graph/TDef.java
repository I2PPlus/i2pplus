package org.rrd4j.graph;

import org.rrd4j.core.FetchData;
import org.rrd4j.data.DataProcessor;

/** <p>Definition for a data source in a graph. @author Mathias Bogaert */
class TDef extends Source {
    /** <p>Fetch data */
    private final FetchData fetchData;
    /** <p>Ds name */
    private final String dsName;

    /**
     * <p>Create a graph definition bound to one fetched datasource.
     *
     * @param name the name this source is published under
     * @param dsName the datasource name to read from the fetch result
     * @param fetchData the fetch result the datasource is read from
     */
    TDef(String name, String dsName, FetchData fetchData) {
        super(name);
        this.dsName = dsName;
        this.fetchData = fetchData;
    }
    /**
     * <p>Data processor to register the datasource with.
     * @param dproc data processor to register the datasource with
     */

    @Override
    void requestData(DataProcessor dproc) {
        dproc.datasource(name, dsName, fetchData);
    }
}
