/*
 * CyberUPnP for Java
 * Copyright (C) Satoshi Konno 2002
 */

package org.cybergarage.upnp.control;

/**
 * <p>Constants and utility values for UPnP control operations. Contains XML namespace definitions,
 * SOAP action strings, and element names used in UPnP control messages.
 */
public class Control {
    /**
     * <p>Constructor. Every value here is a fixed constant string, so an instance
     * holds nothing and the constants are read statically.
     */
    public Control() {}

    /** <p>Default namespace prefix for UPnP control */
    public static final String NS = "u";

    /** <p>SOAP action for querying state variables */
    public static final String QUERY_SOAPACTION =
            "urn:schemas-upnp-org:control-1-0#QueryStateVariable";

    /** <p>XML namespace for UPnP control */
    public static final String XMLNS = "urn:schemas-upnp-org:control-1-0";

    /** <p>Element name for state variable query requests */
    public static final String QUERY_STATE_VARIABLE = "QueryStateVariable";

    /** <p>Element name for state variable query responses */
    public static final String QUERY_STATE_VARIABLE_RESPONSE = "QueryStateVariableResponse";

    /** <p>Element name for variable name in queries */
    public static final String VAR_NAME = "varName";

    /** <p>Element name for return value in responses */
    public static final String RETURN = "return";
}
