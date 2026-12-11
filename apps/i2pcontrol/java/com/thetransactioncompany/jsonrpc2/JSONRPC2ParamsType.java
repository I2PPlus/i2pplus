package com.thetransactioncompany.jsonrpc2;


/**
 * <p>Enumeration of the three parameter types in JSON-RPC 2.0 requests and
 * notifications.
 *
 * <ul>
 *     <li>{@link #NO_PARAMS} The method takes no parameters.
 *     <li>{@link #ARRAY} The method takes positional parameters, packed as a
 *         JSON array, e.g. {@code ["val1", "val2", ...]}.
 *     <li>{@link #OBJECT} The method takes named parameters, packed as a JSON
 *         object, e.g. {@code {"param1":"val1", "param2":"val2", ...}}.
 * </ul>
 *
 */
public enum JSONRPC2ParamsType {


	/**
	 * <p>No parameters.
	 */
	NO_PARAMS,


	/**
	 * <p>Positional parameters, packed as a JSON array.
	 */
	ARRAY,


	/**
	 * <p>Named parameters, packed as a JSON object.
	 */
	OBJECT
}
