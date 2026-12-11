package net.i2p.i2pcontrol.servlets.jsonrpc2handlers;

import com.thetransactioncompany.jsonrpc2.JSONRPC2Error;
import com.thetransactioncompany.jsonrpc2.JSONRPC2Request;
import com.thetransactioncompany.jsonrpc2.JSONRPC2Response;
import com.thetransactioncompany.jsonrpc2.server.MessageContext;
import com.thetransactioncompany.jsonrpc2.server.RequestHandler;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import net.i2p.I2PAppContext;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>JSON-RPC handler for advanced router settings.
 */
public class AdvancedSettingsHandler implements RequestHandler {

    /** <p>The router whose settings are read and written. */
    private final RouterContext _context;
    /** <p>Validates requests and formats replies. */
    private final JSONRPC2Helper _helper;
    /** <p>No method here requires arguments. */
    private static final String[] requiredArgs = {};

    /**
     * <p>Constructor for advanced settings handler.
     * @param ctx router context the settings are read from
     * @param helper JSON-RPC helper instance
     */
    public AdvancedSettingsHandler(RouterContext ctx, JSONRPC2Helper helper) {
        _helper = helper;
        _context = ctx;
    }

    /**
     * <p>Requests handled by this handler.
     *
     * @return method names handled by this handler
     */
    @Override
    public String[] handledRequests() {
        return new String[] {"AdvancedSettings"};
    }

    /** <p>Process an AdvancedSettings request */
    @Override
    @SuppressWarnings("unchecked")
    public JSONRPC2Response process(JSONRPC2Request req, MessageContext ctx) {
        if (req.getMethod().equals("AdvancedSettings")) {
            JSONRPC2Error err = _helper.validateParams(requiredArgs, req);
            if (err != null) {
                return new JSONRPC2Response(err, req.getID());
            }

            if (_context == null) {
                return new JSONRPC2Response(new JSONRPC2Error(
                                                JSONRPC2Error.INTERNAL_ERROR.getCode(),
                                                "RouterContext was not initialized. Query failed"),
                                            req.getID());
            }

            @SuppressWarnings("rawtypes")
            Map<String, Object> inParams = req.getNamedParams();
            Map outParams = new HashMap();

            if (inParams.containsKey("setAll")) {
                Object obj = inParams.get("setAll");
                if (!(obj instanceof Map)) {
                    JSONRPC2Error rpcErr = new JSONRPC2Error(JSONRPC2Error.INVALID_PARAMS.getCode(),
                            "Value of \"setAll\" is not a Map");
                    return new JSONRPC2Response(rpcErr, req.getID());
                }

                @SuppressWarnings("rawtypes")
                Map objMap = (Map) inParams.get("setAll");
                if (objMap.size() > 0)
                {
                    if (!(objMap.keySet().toArray()[0] instanceof String) &&
                            !(objMap.values().toArray()[0] instanceof String)) {
                        JSONRPC2Error rpcErr = new JSONRPC2Error(JSONRPC2Error.INVALID_PARAMS.getCode(),
                                "Map of settings does not contain String keys and values");
                        return new JSONRPC2Response(rpcErr, req.getID());
                    }

                    if (!checkTypes(objMap)) {
                        JSONRPC2Error rpcErr = new JSONRPC2Error(JSONRPC2Error.INTERNAL_ERROR.getCode(),
                                "Some of the supplied values are not strings");
                        return new JSONRPC2Response(rpcErr, req.getID());
                    }

                    Map<String, String> allSettings =  objMap;
                    boolean success = setAdvancedSettings(allSettings, true);
                    if (!success) {
                        JSONRPC2Error rpcErr = new JSONRPC2Error(JSONRPC2Error.INTERNAL_ERROR.getCode(),
                                "Failed to save new config");
                        return new JSONRPC2Response(rpcErr, req.getID());
                    }

                } else {
                    // Empty list of settings submitted
                    boolean success = setAdvancedSettings(null, true);
                    if (!success) {
                        JSONRPC2Error rpcErr = new JSONRPC2Error(JSONRPC2Error.INTERNAL_ERROR.getCode(),
                                "Failed to save new config");
                        return new JSONRPC2Response(rpcErr, req.getID());
                    }
                }
            }

            if (inParams.containsKey("getAll")) {
                outParams.put("getAll", getAdvancedSettings());
            }

            if (inParams.containsKey("set")) {
                Object obj = inParams.get("set");
                if (!(obj instanceof Map)) {
                    JSONRPC2Error rpcErr = new JSONRPC2Error(JSONRPC2Error.INVALID_PARAMS.getCode(),
                            "Value of \"set\" is not a Map");
                    return new JSONRPC2Response(rpcErr, req.getID());
                }

                Map objMap = (Map) inParams.get("set");
                if (objMap.size() > 0)
                {
                    if (!(objMap.keySet().toArray()[0] instanceof String) &&
                            !(objMap.values().toArray()[0] instanceof String)) {
                        JSONRPC2Error rpcErr = new JSONRPC2Error(JSONRPC2Error.INVALID_PARAMS.getCode(),
                                "Map of settings does not contain String keys and values");
                        return new JSONRPC2Response(rpcErr, req.getID());
                    }

                    if (!checkTypes(objMap)) {
                        JSONRPC2Error rpcErr = new JSONRPC2Error(JSONRPC2Error.INTERNAL_ERROR.getCode(),
                                "Some of the supplied values are not strings");
                        return new JSONRPC2Response(rpcErr, req.getID());
                    }

                    Map<String, String> allSettings =  objMap;
                    boolean success = setAdvancedSettings(allSettings, false);
                    if (!success) {
                        JSONRPC2Error rpcErr = new JSONRPC2Error(JSONRPC2Error.INTERNAL_ERROR.getCode(),
                                "Failed to save new config");
                        return new JSONRPC2Response(rpcErr, req.getID());
                    }

                } else {
                    // Empty list of settings submitted
                    JSONRPC2Error rpcErr = new JSONRPC2Error(JSONRPC2Error.INVALID_PARAMS.getCode(),
                            "Map of settings does not contain any entries");
                    return new JSONRPC2Response(rpcErr, req.getID());
                }
            }

            if (inParams.containsKey("get")) {
                Object obj = inParams.get("get");
                if (!(obj instanceof String)) {
                    JSONRPC2Error rpcErr = new JSONRPC2Error(JSONRPC2Error.INVALID_PARAMS.getCode(),
                            "Value of \"get\" is not a string");
                    return new JSONRPC2Response(rpcErr, req.getID());
                }
                String getStr = (String) obj;
                String getVal = getAdvancedSetting(getStr);
                Map<String, String> outMap = new HashMap<>();
                outMap.put(getStr, getVal);
                outParams.put("get", outMap);
            }

            return new JSONRPC2Response(outParams, req.getID());
        } else {
            // Method name not supported
            return new JSONRPC2Response(JSONRPC2Error.METHOD_NOT_FOUND, req.getID());
        }
    }

    /**
     * <p>Reads one router config setting.
     *
     * @param key the config parameter name
     * @return the value, null if unset
     */
    private String getAdvancedSetting(String key) {
        return _context.router().getConfigSetting(key);
    }


    /**
     * <p>Reads the whole router config map.
     *
     * @return every setting, by name
     */
    private Map<String, String> getAdvancedSettings() {
        return _context.router().getConfigMap();
    }

    /**
     * <p>Checks every supplied value is a string.
     *
     * @param newSettings the values from the request
     * @return true if all the values are strings
     */
    private boolean checkTypes(Map<String, Object> newSettings) {
        for (Map.Entry<String, Object> entry : newSettings.entrySet()) {
            if (!(entry.getValue() instanceof String)) {
                return false;
            }
        }

        return true;
    }

    /**
     * <p>Writes the new settings to the router config.
     *
     * @param newSettings the values to write
     * @param clearConfig true to unset every setting not in newSettings
     * @return true if the settings were written
     */
    private boolean setAdvancedSettings(Map<String, String> newSettings, boolean clearConfig) {
        Set<String> unsetKeys = null;

        if (clearConfig) {
            unsetKeys = new HashSet<>(_context.router().getConfigSettings());

            if (newSettings != null) {
                for (String key : newSettings.keySet()) {
                    unsetKeys.remove(key);
                }
            }
        }

        return _context.router().saveConfig(newSettings, unsetKeys);
    }
}
