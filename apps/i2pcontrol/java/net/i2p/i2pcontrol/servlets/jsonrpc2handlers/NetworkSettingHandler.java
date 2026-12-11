package net.i2p.i2pcontrol.servlets.jsonrpc2handlers;

import com.thetransactioncompany.jsonrpc2.JSONRPC2Error;
import com.thetransactioncompany.jsonrpc2.JSONRPC2Request;
import com.thetransactioncompany.jsonrpc2.JSONRPC2Response;
import com.thetransactioncompany.jsonrpc2.server.MessageContext;
import com.thetransactioncompany.jsonrpc2.server.RequestHandler;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.transport.FIFOBandwidthRefiller;
import net.i2p.router.transport.TransportManager;
import net.i2p.router.transport.ntcp.NTCPTransport;
import net.i2p.router.transport.udp.UDPTransport;

/*
 *  Copyright 2011 hottuna (dev@robertfoss.se)
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 */

/**
 * <p>JSON-RPC2 handler for the NetworkSetting method.
 * Manages router network configuration including transport ports, hostnames, bandwidth settings, and UPnP.
 */
public class NetworkSettingHandler implements RequestHandler {
    /** <p>Percent of the limit the burst allowance gives. */
    private static final int BW_BURST_PCT = 110;
    /** <p>Burst allowance window, in seconds. */
    private static final int BW_BURST_TIME = 20;
    /** <p>Reads the request's arguments. */
    private final JSONRPC2Helper _helper;
    /** <p>The router being configured. */
    private final RouterContext _context;

    /**
     * <p>Retains the router context and helper used to manage the settings.
     *
     * @param ctx the router context supplying the network configuration to manage
     * @param helper the shared helper used to build JSONRPC2 responses and access settings
     */
    public NetworkSettingHandler(RouterContext ctx, JSONRPC2Helper helper) {
        _helper = helper;
        _context = ctx;
    }

    /**
     * <p>Method names this handler services.
     *
     * @return method names handled by this handler
     */
    @Override
    public String[] handledRequests() {
        return new String[] {"NetworkSetting"};
    }

    /** <p>Process a NetworkSetting request */
    @Override
    public JSONRPC2Response process(JSONRPC2Request req, MessageContext ctx) {
        if (req.getMethod().equals("NetworkSetting")) {
            return process(req);
        } else {
            // Method name not supported
            return new JSONRPC2Response(JSONRPC2Error.METHOD_NOT_FOUND, req.getID());
        }
    }


    /**
     * <p>Applies or reports the network settings.
     *
     * @param req the request to answer
     * @return the reply to send
     */
    private JSONRPC2Response process(JSONRPC2Request req) {
        JSONRPC2Error err = _helper.validateParams(null, req);
        if (err != null)
            return new JSONRPC2Response(err, req.getID());

        if (_context == null) {
            return new JSONRPC2Response(
                       new JSONRPC2Error(JSONRPC2Error.INTERNAL_ERROR.getCode(),
                                         "RouterContext was not initialized. Query failed"),
                       req.getID());
        }
        Map<String, Object> inParams = req.getNamedParams();
        Map<String, Object> outParams = new HashMap<>(4);

        boolean restartNeeded = false;
        boolean settingsSaved = false;
        String inParam;

        if (inParams.containsKey("i2p.router.net.ntcp.port")) {
            String oldNTCPPort = _context.getProperty(NTCPTransport.PROP_I2NP_NTCP_PORT);
            if ((inParam = (String) inParams.get("i2p.router.net.ntcp.port")) != null) {
                if (oldNTCPPort == null || !oldNTCPPort.equals(inParam.trim())) {
                    Integer newPort;
                    try {
                        newPort = Integer.valueOf(inParam);
                        if (newPort < 1 || newPort > 65535) {
                            throw new NumberFormatException();
                        }
                    } catch (NumberFormatException e) {
                        return new JSONRPC2Response(
                                   new JSONRPC2Error(JSONRPC2Error.INVALID_PARAMS.getCode(),
                                                     "\"i2p.router.net.ntcp.port\" must be a string representing a number in the range 1-65535. " + inParam + " isn't valid."),
                                   req.getID());
                    }
                    Map<String, String> config = new HashMap<>();
                    config.put(NTCPTransport.PROP_I2NP_NTCP_PORT, String.valueOf(newPort));
                    config.put(NTCPTransport.PROP_I2NP_NTCP_AUTO_PORT, "false");
                    _context.router().saveConfig(config, null);
                    restartNeeded = true;
                }
                settingsSaved = true;
            } else {
                String sAutoPort = _context.getProperty(NTCPTransport.PROP_I2NP_NTCP_AUTO_PORT, "true");
                boolean oldAutoPort = "true".equalsIgnoreCase(sAutoPort);
                if (oldAutoPort) {
                    String oldSSUPort = "" + _context.getProperty(UDPTransport.PROP_INTERNAL_PORT, 8887);
                    outParams.put("i2p.router.net.ntcp.port", oldSSUPort);
                } else {
                    outParams.put("i2p.router.net.ntcp.port", oldNTCPPort);
                }
            }
        }

        if (inParams.containsKey("i2p.router.net.ntcp.hostname")) {
            String oldNTCPHostname = _context.getProperty(NTCPTransport.PROP_I2NP_NTCP_HOSTNAME);
            if ((inParam = (String) inParams.get("i2p.router.net.ntcp.hostname")) != null) {
                if (oldNTCPHostname == null || !oldNTCPHostname.equals(inParam.trim())) {
                    _context.router().saveConfig(NTCPTransport.PROP_I2NP_NTCP_HOSTNAME, inParam);
                    restartNeeded = true;
                }
                settingsSaved = true;
            } else {
                outParams.put("i2p.router.net.ntcp.hostname", oldNTCPHostname);
            }
        }

        if (inParams.containsKey("i2p.router.net.ntcp.autoip")) {
            String oldNTCPAutoIP = _context.getProperty(NTCPTransport.PROP_I2NP_NTCP_AUTO_IP);
            if ((inParam = (String) inParams.get("i2p.router.net.ntcp.autoip")) != null) {
                inParam = autoIpValue(inParam);
                if (oldNTCPAutoIP == null || !oldNTCPAutoIP.equals(inParam)) {
                    if ("always".equals(inParam) || "true".equals(inParam) || "false".equals(inParam)) {
                        _context.router().saveConfig(NTCPTransport.PROP_I2NP_NTCP_AUTO_IP, inParam);
                        restartNeeded = true;
                    } else {
                        return new JSONRPC2Response(
                                   new JSONRPC2Error(JSONRPC2Error.INVALID_PARAMS.getCode(),
                                                     "\"i2p.router.net.ntcp.autoip\" can only be always, true or false. " + inParam + " isn't valid."),
                                   req.getID());
                    }
                }
                settingsSaved = true;
            } else {
                outParams.put("i2p.router.net.ntcp.autoip", oldNTCPAutoIP);
            }
        }

        if (inParams.containsKey("i2p.router.net.ssu.port")) {
            String oldSSUPort = "" + _context.getProperty(UDPTransport.PROP_INTERNAL_PORT, 8887);
            if ((inParam = (String) inParams.get("i2p.router.net.ssu.port")) != null) {
                if (oldSSUPort == null || !oldSSUPort.equals(inParam.trim())) {
                    Integer newPort;
                    try {
                        newPort = Integer.valueOf(inParam);
                        if (newPort < 1 || newPort > 65535) {
                            throw new NumberFormatException();
                        }
                    } catch (NumberFormatException e) {
                        return new JSONRPC2Response(
                                   new JSONRPC2Error(JSONRPC2Error.INVALID_PARAMS.getCode(),
                                                     "\"i2p.router.net.ssu.port\" must be a string representing a number in the range 1-65535. " + inParam + " isn't valid."),
                                   req.getID());
                    }
                    Map<String, String> config = new HashMap<>();
                    config.put(UDPTransport.PROP_EXTERNAL_PORT, String.valueOf(newPort));
                    config.put(UDPTransport.PROP_INTERNAL_PORT, String.valueOf(newPort));
                    config.put(UDPTransport.PROP_FIXED_PORT, Boolean.TRUE.toString());
                    _context.router().saveConfig(config, null);
                    restartNeeded = true;
                }
                settingsSaved = true;
            } else {
                outParams.put("i2p.router.net.ssu.port", oldSSUPort);
            }
        }

        if (inParams.containsKey("i2p.router.net.ssu.hostname")) {
            String oldSSUHostname = _context.getProperty(UDPTransport.PROP_EXTERNAL_HOST);
            if ((inParam = (String) inParams.get("i2p.router.net.ssu.hostname")) != null) {
                if (oldSSUHostname == null || !oldSSUHostname.equals(inParam.trim())) {
                    _context.router().saveConfig(UDPTransport.PROP_EXTERNAL_HOST, inParam);
                    restartNeeded = true;
                }
                settingsSaved = true;
            } else {
                outParams.put("i2p.router.net.ssu.hostname", oldSSUHostname);
            }
        }

        if (inParams.containsKey("i2p.router.net.ssu.autoip")) {
            String oldSSUAutoIP =  _context.getProperty(UDPTransport.PROP_SOURCES);
            if ((inParam = (String) inParams.get("i2p.router.net.ssu.autoip")) != null) {
                inParam = autoIpValue(inParam);
                if (oldSSUAutoIP == null || !oldSSUAutoIP.equals(inParam)) {
                    if (inParam.equals("ssu") || inParam.equals("local,ssu") || inParam.equals("upnp,ssu") || inParam.equals("local,upnp,ssu")) {
                        _context.router().saveConfig(UDPTransport.PROP_SOURCES, inParam);
                        restartNeeded = true;
                    } else {
                        return new JSONRPC2Response(
                                   new JSONRPC2Error(JSONRPC2Error.INVALID_PARAMS.getCode(),
                                                     "\"i2p.router.net.ssu.autoip\" can only be ssu/local,upnp,ssu/local/ssu/upnp,ssu. " + inParam + " isn't valid."),
                                   req.getID());
                    }
                }
                settingsSaved = true;
            } else {
                outParams.put("i2p.router.net.ssu.autoip", oldSSUAutoIP);
            }
        }

        // Non-setable key.
        if (inParams.containsKey("i2p.router.net.ssu.detectedip") &&
            inParams.get("i2p.router.net.ssu.autoip") == null) {
            byte[] ipBytes = _context.router().getRouterInfo().getTargetAddress("SSU").getIP();
            try {
                InetAddress i = InetAddress.getByAddress(ipBytes);
                outParams.put("i2p.router.net.ssu.detectedip", i.getHostAddress());
            } catch (UnknownHostException e) {
                outParams.put("i2p.router.net.ssu.detectedip", "Failed to parse ip address");
            }
        }

        if (inParams.containsKey("i2p.router.net.upnp")) {
            String oldUPNP = _context.getProperty(TransportManager.PROP_ENABLE_UPNP);
            if ((inParam = (String) inParams.get("i2p.router.net.upnp")) != null) {
                if (oldUPNP == null || !oldUPNP.equals(inParam.trim())) {
                    _context.router().saveConfig(TransportManager.PROP_ENABLE_UPNP, inParam);
                    restartNeeded = true;
                }
                settingsSaved = true;
            } else {
                outParams.put("i2p.router.net.upnp", oldUPNP);
            }
        }

        if (inParams.containsKey("i2p.router.net.bw.share")) {
            String oldShare = _context.router().getConfigSetting(Router.PROP_BANDWIDTH_SHARE_PERCENTAGE);
            if ((inParam = (String) inParams.get("i2p.router.net.bw.share")) != null) {
                if (oldShare == null || !oldShare.equals(inParam.trim())) {
                    int percent;
                    try {
                        percent = Integer.parseInt(inParam);
                        if (percent < 0 || percent > 100 || inParam.isEmpty()) {
                            throw new NumberFormatException();
                        }
                    } catch (NumberFormatException e) {
                        return new JSONRPC2Response(
                                   new JSONRPC2Error(JSONRPC2Error.INVALID_PARAMS.getCode(),
                                                     "\"i2p.router.net.bw.share\" A positive integer must supplied, \"" + inParam + "\" isn't valid"),
                                   req.getID());
                    }
                    _context.router().saveConfig(Router.PROP_BANDWIDTH_SHARE_PERCENTAGE, inParam);
                }
                settingsSaved = true;
            } else {
                outParams.put("i2p.router.net.bw.share", oldShare);
            }
        }

        if (inParams.containsKey("i2p.router.net.bw.in")) {
            String oldBWIn = _context.getProperty(FIFOBandwidthRefiller.PROP_INBOUND_BANDWIDTH);
            if ((inParam = (String) inParams.get("i2p.router.net.bw.in")) != null) {
                int rate;
                try {
                    rate = Integer.parseInt(inParam);
                    if (rate < 0 || inParam.isEmpty()) {
                        throw new NumberFormatException();
                    }
                } catch (NumberFormatException e) {
                    return new JSONRPC2Response(
                               new JSONRPC2Error(JSONRPC2Error.INVALID_PARAMS.getCode(),
                                                 "\"i2p.router.net.bw.in\" A positive integer must supplied, " + inParam + " isn't valid"),
                               req.getID());
                }
                int burstRate = (rate * BW_BURST_PCT) / 100;
                int burstSize = (burstRate * BW_BURST_TIME);
                if (oldBWIn == null || !oldBWIn.equals(Integer.toString(rate))) {
                    Map<String, String> config = new HashMap<>();
                    config.put(FIFOBandwidthRefiller.PROP_INBOUND_BANDWIDTH, Integer.toString(rate));
                    config.put(FIFOBandwidthRefiller.PROP_INBOUND_BURST_BANDWIDTH, Integer.toString(burstRate));
                    config.put(FIFOBandwidthRefiller.PROP_INBOUND_BANDWIDTH_PEAK, Integer.toString(burstSize));
                    _context.router().saveConfig(config, null);
                    _context.bandwidthLimiter().reinitialize();
                }
                settingsSaved = true;
            } else {
                outParams.put("i2p.router.net.bw.in", oldBWIn);
            }
        }
        if (inParams.containsKey("i2p.router.net.bw.out")) {
            String oldBWOut = _context.getProperty(FIFOBandwidthRefiller.PROP_OUTBOUND_BANDWIDTH);
            if ((inParam = (String) inParams.get("i2p.router.net.bw.out")) != null) {
                int rate;
                try {
                    rate = Integer.parseInt(inParam);
                    if (rate < 0 || inParam.isEmpty())
                        throw new NumberFormatException();
                } catch (NumberFormatException e) {
                    return new JSONRPC2Response(
                               new JSONRPC2Error(JSONRPC2Error.INVALID_PARAMS.getCode(),
                                                 "\"i2p.router.net.bw.out\" A positive integer must supplied, " + inParam + " isn't valid"),
                               req.getID());
                }
                int burstRate = (rate * BW_BURST_PCT) / 100;
                int burstSize = (burstRate * BW_BURST_TIME);
                if (oldBWOut == null || !oldBWOut.equals(Integer.toString(rate))) {
                    Map<String, String> config = new HashMap<>();
                    config.put(FIFOBandwidthRefiller.PROP_OUTBOUND_BANDWIDTH, Integer.toString(rate));
                    config.put(FIFOBandwidthRefiller.PROP_OUTBOUND_BURST_BANDWIDTH, Integer.toString(burstRate));
                    config.put(FIFOBandwidthRefiller.PROP_OUTBOUND_BANDWIDTH_PEAK, Integer.toString(burstSize));
                    _context.router().saveConfig(config, null);
                    _context.bandwidthLimiter().reinitialize();
                }
                settingsSaved = true;
            } else {
                outParams.put("i2p.router.net.bw.out", oldBWOut);
            }
        }
        if (inParams.containsKey("i2p.router.net.laptopmode")) {
            String oldLaptopMode = _context.getProperty(UDPTransport.PROP_LAPTOP_MODE);
            if ((inParam = (String) inParams.get("i2p.router.net.laptopmode")) != null) {
                if (oldLaptopMode == null || !oldLaptopMode.equals(inParam.trim())) {
                    _context.router().saveConfig(UDPTransport.PROP_LAPTOP_MODE, String.valueOf(inParam));
                }
                settingsSaved = true;
            } else {
                outParams.put("i2p.router.net.laptopmode", oldLaptopMode);
            }
        }

        if (settingsSaved)
            _context.router().saveConfig();

        outParams.put("SettingsSaved", settingsSaved);
        outParams.put("RestartNeeded", restartNeeded);
        return new JSONRPC2Response(outParams, req.getID());
    }

    /**
     * <p>The form an auto-IP parameter is compared and saved in: trimmed and
     * folded to lower case with ROOT rather than the JVM's default locale. The
     * result is compared with {@code equals()} against ASCII literals here and
     * then written to {@code router.config}, where the transport compares it
     * again, so both sides have to use one fold and it has to stay ASCII. No
     * accepted value carries an ASCII {@code I} today, so this changes nothing
     * as the code stands; it is the house form, and it stops whoever widens
     * either set from inheriting a dotless {@code ı} under tr or az.
     * Package-visible so the fold can be pinned by test.
     *
     * @param value the parameter as the JSON-RPC client sent it
     * @return the value to compare against the accepted set and to save
     * @since 0.9.72+
     */
    static String autoIpValue(String value) {
        return value.trim().toLowerCase(Locale.ROOT);
    }
}
