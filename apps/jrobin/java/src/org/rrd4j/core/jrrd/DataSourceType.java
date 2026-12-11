package org.rrd4j.core.jrrd;

import org.rrd4j.DsType;

/**
 * <p>Class DataSourceType
 *
 * @version $Revision: 1.1 $
 */
public enum DataSourceType {
    /** <p>Counter data source type. */
    COUNTER {
        @Override
        public DsType getDsType() {
            return DsType.COUNTER;
        }
    },

    /** <p>Absolute data source type. */
    ABSOLUTE {
        @Override
        public DsType getDsType() {
            return DsType.ABSOLUTE;
        }
    },

    /** <p>Gauge data source type. */
    GAUGE {
        @Override
        public DsType getDsType() {
            return DsType.GAUGE;
        }
    },

    /** <p>Derive data source type. */
    DERIVE {
        @Override
        public DsType getDsType() {
            return DsType.DERIVE;
        }
    },

    /** <p>Computed data source type (CDEF). */
    CDEF {
        @Override
        public DsType getDsType() {
            throw new UnsupportedOperationException("CDEF not supported");
        }
    };

    /**
     * <p>The value.
     */
    /**
     * <p>Get the ds type.
     *
     * @return the underlying DsType; CDEF throws UnsupportedOperationException instead
     */
    public abstract DsType getDsType();
}
