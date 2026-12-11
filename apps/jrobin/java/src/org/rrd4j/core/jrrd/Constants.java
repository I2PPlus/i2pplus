package org.rrd4j.core.jrrd;

/**
 * <p>Constants for RRD file format definitions.
 */
interface Constants {
    /** <p>Constant <code>DS_NAM_SIZE=20</code> */
    int DS_NAM_SIZE = 20;

    /** <p>Constant <code>DST_SIZE=20</code> */
    int DST_SIZE = 20;

    /** <p>Constant <code>CF_NAM_SIZE=20</code> */
    int CF_NAM_SIZE = 20;

    /** <p>Constant <code>LAST_DS_LEN=30</code> */
    int LAST_DS_LEN = 30;

    /** <p>Constant <code>COOKIE="RRD"</code> */
    String COOKIE = "RRD";

    /** <p>Constant <code>MAX_SUPPORTED_VERSION=3</code> */
    int MAX_SUPPORTED_VERSION = 3;

    /** <p>Constant <code>UNDEFINED_VERSION="UNDEF"</code> */
    String UNDEFINED_VERSION = "UNDEF";

    /** <p>Constant <code>UNDEFINED_VERSION_AS_INT=-1</code> */
    int UNDEFINED_VERSION_AS_INT = -1;

    /** <p>Constant <code>VERSION_WITH_LAST_UPDATE_SEC=3</code> */
    int VERSION_WITH_LAST_UPDATE_SEC = 3;

    /** <p>Constant <code>FLOAT_COOKIE=8.642135E130</code> */
    double FLOAT_COOKIE = 8.642135E130;

    /** <p>Constant <code>SIZE_OF_DOUBLE=8</code> */
    int SIZE_OF_DOUBLE = 8;
}
