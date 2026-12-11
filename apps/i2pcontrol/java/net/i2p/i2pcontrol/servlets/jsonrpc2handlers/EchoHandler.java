package net.i2p.i2pcontrol.servlets.jsonrpc2handlers;

import com.thetransactioncompany.jsonrpc2.JSONRPC2Error;
import com.thetransactioncompany.jsonrpc2.JSONRPC2Request;
import com.thetransactioncompany.jsonrpc2.JSONRPC2Response;
import com.thetransactioncompany.jsonrpc2.server.MessageContext;
import com.thetransactioncompany.jsonrpc2.server.RequestHandler;
import java.util.HashMap;
import java.util.Map;

/**
 * <p>JSON-RPC2 handler for the Echo method.
 * Returns the provided echo string as a simple test mechanism for the I2PControl API.
 */
public class EchoHandler implements RequestHandler {

    /** <p>The argument names this method requires. */
    private static final String[] requiredArgs = {"Echo"};
    /** <p>Checks the token a request carries. */
    private final JSONRPC2Helper _helper;

    /**
     * <p>Retains the shared helper used to validate Echo request parameters.
     *
     * @param helper shared I2PControl helper used to validate request parameters
     */
    public EchoHandler(JSONRPC2Helper helper) {
        _helper = helper;
    }

    /**
     * <p>Method names this handler services.
     *
     * @return method names handled by this handler
     */
    @Override
    public String[] handledRequests() {
        return new String[] {"Echo"};
    }

    /** <p>Process an Echo request */
    @Override
    public JSONRPC2Response process(JSONRPC2Request req, MessageContext ctx) {
        if (req.getMethod().equals("Echo")) {
            JSONRPC2Error err = _helper.validateParams(requiredArgs, req);
            if (err != null)
                return new JSONRPC2Response(err, req.getID());

            Map<String, Object> inParams = req.getNamedParams();
            String echo = (String) inParams.get("Echo");
            Map<String, Object> outParams = new HashMap<>(4);
            outParams.put("Result", echo);
            return new JSONRPC2Response(outParams, req.getID());
        }
        else {
            // Method name not supported
            return new JSONRPC2Response(JSONRPC2Error.METHOD_NOT_FOUND, req.getID());
        }
    }
}
