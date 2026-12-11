package net.i2p.router.web.helpers;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import net.i2p.data.DataHelper;
import net.i2p.router.Router;
import net.i2p.router.transport.FIFOBandwidthRefiller;
import net.i2p.router.transport.TransportManager;
import net.i2p.router.transport.TransportUtil;
import net.i2p.router.transport.udp.UDPTransport;
import net.i2p.router.web.ConfigServiceHandler;
import net.i2p.router.web.FormHandler;
import net.i2p.util.Addresses;

/**
 * <p>Handler to deal with form submissions from the main config form and act
 * upon the values.
 * <p>
 * Used for both /config and /confignet.
 */
public class ConfigNetHandler extends FormHandler {

    /**
     * <p>Create a new handler.
     */
    public ConfigNetHandler() {}

    /** <p>True when the form was submitted to save. */
    private boolean _saveRequested;
    /** <p>Form flag for requiring introductions. */
    private boolean _requireIntroductions;
    /** <p>Form flag for hidden mode. */
    private boolean _hiddenMode;
    /** <p>Form flag for dynamic key re-creation. */
    private boolean _dynamicKeys;
    /** <p>Form value for the NTCP bind address. */
    private String _ntcpHostname;
    /** <p>Form value for the NTCP port. */
    private String _ntcpPort;
    /** <p>Form value for the UDP bind address. */
    private String _udpHost1;
    /** <p>Form value for the UDP port. */
    private String _udpPort;
    /** <p>Form value for the UDP auto-detected IP. */
    private String _udpAutoIP;
    /** <p>Form value for the NTCP auto-detected IP. */
    private String _ntcpAutoIP;
    /** <p>Form flag for picking a random NTCP port. */
    private boolean _ntcpAutoPort;
    /** <p>Form flag for enabling UPnP. */
    private boolean _upnp;
    /** <p>Form flag for the laptop mode. */
    private boolean _laptop;
    /** <p>Form value for the inbound bandwidth limit. */
    private String _inboundRate;
    /** <p>Form value for the outbound bandwidth limit. */
    private String _outboundRate;
    /** <p>Form value for the share percentage. */
    private String _sharePct;
    /** <p>True to save the bandwidth limits only. */
    private boolean _ratesOnly;
    /** <p>Form flag for disabling UDP. */
    private boolean _udpDisabled;
    /** <p>Form value for the IPv6 mode. */
    private String _ipv6Mode;
    /** <p>Form flag for forcing IPv4 firewalled. */
    private boolean _ipv4Firewalled;
    /** <p>Form flag for forcing IPv6 firewalled. */
    private boolean _ipv6Firewalled;
    /** <p>Config changes to show after a save. */
    private final Map<String, String> changes = new HashMap<>();
    /** <p>Config key for hidden mode. */
    private static final String PROP_HIDDEN = Router.PROP_HIDDEN_HIDDEN; // see Router for other choice

    /**
     * <p>Applies the submitted form, saving when a save was requested.
     */
    @Override
    protected void processForm() {
        if (_saveRequested || ((_action != null) && (_t("Save changes").equals(_action)))) {
            saveChanges();
        }
    }

    /**
     * <p>Set that the user wants to save.
     * @param moo a placeholder for the setter signature; the value is never read
     */
    public void setSave(String moo) { _saveRequested = true; }
    /**
     * <p>Set that the user wants to require introducers.
     * @param moo a placeholder for the setter signature; the value is never read
     */
    public void setRequireIntroductions(String moo) { _requireIntroductions = true; }
    /**
     * <p>Set that the user wants dynamic keys.
     * @param moo a placeholder for the setter signature; the value is never read
     */
    public void setDynamicKeys(String moo) { _dynamicKeys = true; }
    /**
     * <p>Enable load testing.
     * @param moo a placeholder for the setter signature; the value is never read
     */
    public void setEnableloadtesting(String moo) { }
    /**
     * <p>Set the UDP address detection mode and whether the address is withheld.
     * @param mode comma-separated list of IP address detection sources to use
     *             ("local", "upnp", "ssu"), "fixed" to use the manually entered
     *             address, or "hidden" to withhold our address from the NetDb
     */
    public void setUdpAutoIP(String mode) {
        _udpAutoIP = mode;
        _hiddenMode = "hidden".equals(mode);
    }
    /**
     * <p>Set the NTCP auto IP mode.
     * @param mode the auto IP mode
     */
    public void setNtcpAutoIP(String mode) {
        _ntcpAutoIP = mode;
    }
    /**
     * <p>Set the NTCP auto port mode.
     * @param mode the auto port mode
     */
    public void setNtcpAutoPort(String mode) {
        _ntcpAutoPort = mode.equals("2");
    }

    /**
     * <p>Set that the user wants UPnP enabled.
     * @param moo a placeholder for the setter signature; the value is never read
     */
    public void setUpnp(String moo) { _upnp = true; }
    /**
     * <p>Set that the user wants laptop mode enabled.
     * @param moo a placeholder for the setter signature; the value is never read
     */
    public void setLaptop(String moo) { _laptop = true; }

    /**
     * <p>Set whether IPv4 is firewalled.
     * @param moo a placeholder for the setter signature; the value is never read
     * @since 0.9.20
     */
    public void setIPv4Firewalled(String moo) { _ipv4Firewalled = true; }

    /**
     * <p>Set whether IPv6 is firewalled.
     * @param moo a placeholder for the setter signature; the value is never read
     * @since 0.9.28
     */
    public void setIPv6Firewalled(String moo) { _ipv6Firewalled = true; }

    /**
     * <p>Set the NTCP hostname.
     * @param host the hostname to store, trimmed of surrounding whitespace;
     *             null stores null
     */
    public void setNtcphost(String host) {
        _ntcpHostname = (host != null ? host.trim() : null);
    }
    /**
     * <p>Set the NTCP port.
     * @param port the port number
     */
    public void setNtcpport(String port) {
        _ntcpPort = (port != null ? port.trim() : null);
    }
    /**
     * <p>Set the first UDP host.
     * @param host the hostname to store, trimmed of surrounding whitespace;
     *             null stores null
     */
    public void setUdpHost1(String host) {
        _udpHost1 = (host != null ? host.trim() : null);
    }
    /**
     * <p>Set the UDP port.
     * @param port the port number
     */
    public void setUdpPort(String port) {
        _udpPort = (port != null ? port.trim() : null);
    }
    /**
     * <p>Set the inbound rate.
     * @param rate the inbound rate
     */
    public void setInboundrate(String rate) {
        _inboundRate = (rate != null ? rate.trim() : null);
    }

    /**
     * <p>Set the outbound rate.
     * @param rate the outbound rate
     */
    public void setOutboundrate(String rate) {
        _outboundRate = (rate != null ? rate.trim() : null);
    }

    /**
     * <p>Set the share percentage.
     * @param pct the percentage to store, trimmed of surrounding whitespace;
     *            null leaves the percentage out of the pending changes
     */
    public void setSharePercentage(String pct) {
        _sharePct = (pct != null ? pct.trim() : null);
    }

    /**
     * <p>Set rates-only mode (skip IP/transport changes).
     * @param foo a placeholder for the setter signature; the value is never read
     * @since 0.8.12
     */
    public void setRatesOnly(String foo) {
        _ratesOnly = true;
    }

    /**
     * <p>Set whether UDP transport is disabled.
     * @param foo the disable UDP mode
     * @since 0.8.13
     */
    public void setDisableUDP(String foo) {
        _udpDisabled = "disabled".equals(foo);
    }

    /**
     * <p>Set the IPv6 mode configuration.
     * @param mode the IPv6 mode
     */
    public void setIpv6(String mode) {
        _ipv6Mode = mode;
    }

    /**
     * <p>The user made changes to the network config and wants to save them, so
     * lets go ahead and do so.
     */
    private void saveChanges() {
        boolean restartRequired = false;
        boolean fullRestartRequired = false;
        boolean error = false;
        List<String> removes = new ArrayList<>();

        if (!_ratesOnly) {
            // IP Settings
            String oldUdp = _context.getProperty(UDPTransport.PROP_SOURCES,
                                                 _context.router().isHidden() ? "hidden" : UDPTransport.DEFAULT_SOURCES);
            String oldUHost = _context.getProperty(UDPTransport.PROP_EXTERNAL_HOST, "");
            // force change to fixed if user enters a hostname/IP
            if (_udpHost1 != null && !_udpHost1.isEmpty())
                _udpAutoIP = "fixed";
            if (_udpAutoIP != null) {
                String uhost = "";
                if (_udpAutoIP.equals("fixed")) {
                    if (_settings == null)
                        _settings = Collections.EMPTY_MAP;
                    Set<String> addrs = new TreeSet<>();
                    for (Object o : _settings.keySet()) {
                        String k = (String) o;
                        if (k.startsWith("addr_")) {
                            String v = DataHelper.stripHTML(k.substring(5));
                            if (!v.isEmpty())
                                addrs.add(v);
                        }
                    }
                    if (_udpHost1 != null && !_udpHost1.isEmpty()) {
                        if (verifyAddress(_udpHost1)) {
                            addrs.add(_udpHost1);
                        } else {
                            // verifyAddress() outputs form error
                            error = true;
                        }
                    }
                    int tot = addrs.size();
                    int i = 0;
                    if (tot > 0) {
                        StringBuilder buf = new StringBuilder(128);
                        for (String addr : addrs) {
                            buf.append(addr);
                            if (++i < tot)
                                buf.append(',');
                        }
                        uhost = buf.toString();
                        changes.put(UDPTransport.PROP_EXTERNAL_HOST, uhost);
                    } else {
                        _udpAutoIP = UDPTransport.DEFAULT_SOURCES;
                        removes.add(UDPTransport.PROP_EXTERNAL_HOST);
                    }
                } else {
                    // not fixed
                    if (!oldUHost.isEmpty())
                        removes.add(UDPTransport.PROP_EXTERNAL_HOST);
                }
                changes.put(UDPTransport.PROP_SOURCES, _udpAutoIP);
                if ((!oldUdp.equals(_udpAutoIP)) || (!oldUHost.equals(uhost))) {
                   addFormNotice(_t("Updating IP address") + "...");
                   restartRequired = true;
                }
            }
            if (_ipv6Mode != null) {
                // take care not to set default, as it will change
                String tcp6 = _context.getProperty(TransportUtil.NTCP_IPV6_CONFIG);
                if (tcp6 == null)
                    tcp6 = TransportUtil.DEFAULT_IPV6_CONFIG.toConfigString();
                String udp6 = _context.getProperty(TransportUtil.SSU_IPV6_CONFIG);
                if (udp6 == null)
                    udp6 = TransportUtil.DEFAULT_IPV6_CONFIG.toConfigString();
                boolean ch = false;
                if (!_ipv6Mode.equals(tcp6)) {
                    changes.put(TransportUtil.NTCP_IPV6_CONFIG, _ipv6Mode);
                    ch = true;
                }
                if (!_ipv6Mode.equals(udp6)) {
                    changes.put(TransportUtil.SSU_IPV6_CONFIG, _ipv6Mode);
                    ch = true;
                }
                if (ch)
                    addFormNotice(_t("Updating IPv6 setting") + "...", true);
            }

            // NTCP Settings
            // Normalize some things to make the following code a little easier...
            String oldNHost = _context.getProperty(ConfigNetHelper.PROP_I2NP_NTCP_HOSTNAME, "");
            String oldNPort = _context.getProperty(ConfigNetHelper.PROP_I2NP_NTCP_PORT, "");
            String oldAutoHost = _context.getProperty(ConfigNetHelper.PROP_I2NP_NTCP_AUTO_IP, "true");
            String sAutoPort = _context.getProperty(ConfigNetHelper.PROP_I2NP_NTCP_AUTO_PORT, "true");
            boolean oldAutoPort = Boolean.parseBoolean(sAutoPort);
            if (_ntcpHostname == null) _ntcpHostname = "";
            if (_ntcpPort == null) _ntcpPort = "";
            if (_ntcpAutoIP == null) _ntcpAutoIP = "true";
            boolean oldNTCPEnabled = _context.getBooleanPropertyDefaultTrue(TransportManager.PROP_ENABLE_NTCP);

            if ((!oldAutoHost.equals(_ntcpAutoIP)) || ! oldNHost.equalsIgnoreCase(_ntcpHostname)) {
                boolean valid = true;
                if ("disabled".equals(_ntcpAutoIP)) {
                    addFormNotice(_t("Disabling TCP completely") + "...");
                } else if ("false".equals(_ntcpAutoIP) && !_ntcpHostname.isEmpty()) {
                    valid = verifyAddress(_ntcpHostname);
                    if (valid) {
                        changes.put(ConfigNetHelper.PROP_I2NP_NTCP_HOSTNAME, _ntcpHostname);
                        addFormNotice(_t("Updating TCP address to {0}", _ntcpHostname), true);
                    } else {
                        error = true;
                    }
                } else {
                    removes.add(ConfigNetHelper.PROP_I2NP_NTCP_HOSTNAME);
                    if ("false".equals(_ntcpAutoIP))
                        addFormNotice(_t("Disabling inbound TCP") + "...", true);
                    else
                        addFormNotice(_t("Updating inbound TCP address to auto") + "...", true); // true or always
                }
                if (valid) {
                    changes.put(ConfigNetHelper.PROP_I2NP_NTCP_AUTO_IP, _ntcpAutoIP);
                    boolean ntcpEnabled = !"disabled".equals(_ntcpAutoIP);
                    changes.put(TransportManager.PROP_ENABLE_NTCP, Boolean.toString(ntcpEnabled));
                    restartRequired = true;
                    if (oldNTCPEnabled != ntcpEnabled)
                        fullRestartRequired = true;
                }
            }
            if (oldAutoPort != _ntcpAutoPort || ! oldNPort.equals(_ntcpPort)) {
                if (!_ntcpPort.isEmpty() && !_ntcpAutoPort) {
                    int port = Addresses.getPort(_ntcpPort);
                    if (port != 0) {
                        changes.put(ConfigNetHelper.PROP_I2NP_NTCP_PORT, _ntcpPort);
                        addFormNotice(_t("Updating TCP port to {0}", _ntcpPort) + "...", true);
                        if (port < 1024) {
                            addFormError(_t("Warning - ports less than 1024 are not recommended"), true);
                            error = true;
                        }
                    } else {
                        addFormError(_t("Invalid port") + ": " + _ntcpPort);
                        error = true;
                    }
                } else {
                    removes.add(ConfigNetHelper.PROP_I2NP_NTCP_PORT);
                    addFormNotice(_t("Updating inbound TCP port to auto") + "...", true);
                }
                changes.put(ConfigNetHelper.PROP_I2NP_NTCP_AUTO_PORT, Boolean.toString(_ntcpAutoPort));
                restartRequired = true;
            }

            // UDP Settings
            if ( (_udpPort != null) && (!_udpPort.isEmpty()) ) {
                String oldPort = _context.getProperty(UDPTransport.PROP_INTERNAL_PORT, "unset");
                if (!oldPort.equals(_udpPort)) {
                    int port = Addresses.getPort(_udpPort);
                    if (port != 0) {
                        changes.put(UDPTransport.PROP_INTERNAL_PORT, _udpPort);
                        changes.put(UDPTransport.PROP_EXTERNAL_PORT, _udpPort);
                        changes.put(UDPTransport.PROP_FIXED_PORT, Boolean.TRUE.toString());
                        addFormNotice(_t("Updating UDP port to {0}", _udpPort));
                        if (port < 1024) {
                            addFormError(_t("Warning - ports less than 1024 are not recommended"), true);
                            error = true;
                        } else {
                            restartRequired = true;
                        }
                    } else {
                        addFormError(_t("Invalid port") + ": " + _udpPort, true);
                        error = true;
                    }
                }
            }

        }

        boolean ratesUpdated = updateRates();

        boolean switchRequired = false;
        if (!_ratesOnly) {
            // If hidden mode value changes, restart is required
            switchRequired = _hiddenMode != _context.router().isHidden();
            if (switchRequired) {
                changes.put(PROP_HIDDEN, Boolean.toString(_hiddenMode));
                if (_hiddenMode)
                    addFormError(_t("Gracefully restarting into Hidden Router Mode") + "...", true);
                else
                    addFormError(_t("Gracefully restarting to exit Hidden Router Mode") + "...", true);
            }

            changes.put(Router.PROP_REBUILD_KEYS, Boolean.toString(switchRequired));
            changes.put(Router.PROP_DYNAMIC_KEYS, Boolean.toString(_dynamicKeys));

            if (_context.getBooleanPropertyDefaultTrue(TransportManager.PROP_ENABLE_UPNP) !=
                _upnp) {
                // This is minor, don't set restartRequired
                if (_upnp)
                    addFormNotice(_t("Enabling UPnP") + "...", true);
                else
                    addFormNotice(_t("Disabling UPnP") + "...", true);
                fullRestartRequired = true;
            }
            changes.put(TransportManager.PROP_ENABLE_UPNP, Boolean.toString(_upnp));

            if (Boolean.parseBoolean(_context.getProperty(UDPTransport.PROP_LAPTOP_MODE)) !=
                _laptop) {
                // This is minor, don't set restartRequired
                if (_laptop)
                    addFormNotice(_t("Enabling laptop mode") + "...", true);
                else
                    addFormNotice(_t("Disabling laptop mode") + "...", true);
            }
            changes.put(UDPTransport.PROP_LAPTOP_MODE, Boolean.toString(_laptop));

            if (Boolean.parseBoolean(_context.getProperty(TransportUtil.PROP_IPV4_FIREWALLED)) !=
                _ipv4Firewalled) {
                if (_ipv4Firewalled)
                    addFormNotice(_t("Disabling inbound IPv4") + "...", true);
                else
                    addFormNotice(_t("Enabling inbound IPv4") + "...", true);
                restartRequired = true;
            }
            changes.put(TransportUtil.PROP_IPV4_FIREWALLED, Boolean.toString(_ipv4Firewalled));

            if (Boolean.parseBoolean(_context.getProperty(TransportUtil.PROP_IPV6_FIREWALLED)) !=
                _ipv6Firewalled) {
                if (_ipv6Firewalled)
                    addFormNotice(_t("Disabling inbound IPv6") + "...", true);
                else
                    addFormNotice(_t("Enabling inbound IPv6") + "...", true);
                restartRequired = true;
            }
            changes.put(TransportUtil.PROP_IPV6_FIREWALLED, Boolean.toString(_ipv6Firewalled));

            if (_context.getBooleanPropertyDefaultTrue(TransportManager.PROP_ENABLE_UDP) !=
                !_udpDisabled) {
                if (_udpDisabled)
                    addFormNotice(_t("Disabling UDP") + "...", true);
                else
                    addFormNotice(_t("Enabling UDP") + "...", true);
                fullRestartRequired = true;
            }
            changes.put(TransportManager.PROP_ENABLE_UDP, Boolean.toString(!_udpDisabled));

            if (_requireIntroductions) {
                changes.put(UDPTransport.PROP_FORCE_INTRODUCERS, "true");
                addFormNotice(_t("Requiring SSU introducers"));
            } else {
                removes.add(UDPTransport.PROP_FORCE_INTRODUCERS);
            }

            // Hidden in the GUI
            //LoadTestManager.setEnableLoadTesting(_context, _enableLoadTesting);
        }

        boolean saved = _context.router().saveConfig(changes, removes);
        if (saved)
            addFormNotice(_t("Configuration saved successfully"), true);
        else
            addFormError(_t("Error saving the configuration (applied but not saved) - please see the error logs"), true);

        // this has to be after the save
        if (ratesUpdated)
            _context.bandwidthLimiter().reinitialize();

        if (saved && !error) {
            if (switchRequired) {
                hiddenSwitch();
            } else if (fullRestartRequired) {
                addFormNotice(_t("Restart required to take effect"), true);
            } else if (restartRequired) {
                // Wow this dumps all conns immediately and really isn't nice
                addFormNotice(_t("Performing a soft restart") + "...", true);
                _context.router().restart();
                // restart() returns immediately now
                //addFormNotice("Soft restart complete");

                // Most of the time we aren't changing addresses, just enabling or disabling
                // things, so let's try just a new routerInfo and see how that works.
                // Maybe we should restart if we change addresses though?
                // No, this doesn't work well, really need to call SSU Transport externalAddressReceived(),
                // but that's hard to get to, and doesn't handle port changes, etc.
                // So don't do this...
            }
        }
    }

    /**
     * <p>Do basic verification of address here to prevent problems later.
     *
     * @param addr the address string to verify
     * @return true if the address parses and is publicly routable; false adds a
     *         form error describing which check failed
     * @since 0.8.9
     */
    private boolean verifyAddress(String addr) {
        if (addr == null || addr.length() <= 0)
            return false;
        byte[] iab = Addresses.getIP(addr);
        if (iab == null) {
            addFormError(_t("Invalid address") + ": " + addr, true);
            return false;
        }
        // TODO set IPv6 arg based on configuration?
        boolean rv = TransportUtil.isPubliclyRoutable(iab, true);
        if (!rv)
            addFormError(_t("The hostname or IP {0} is not publicly routable", addr), true);
        return rv;
    }

    /**
     * <p>A full restart is required to apply a hidden mode change. The new keys
     * are not built on shutdown: {@link Router#PROP_REBUILD_KEYS} has been
     * saved as true, so the next startup kills the old keys. There is no
     * rekey-only path here, and registerWrapperNotifier() is safe to call
     * whether or not a wrapper is present - its shutdown task notifies the
     * wrapper only when there is one.
     */
    private void hiddenSwitch() {
        ConfigServiceHandler.registerWrapperNotifier(_context, Router.EXIT_GRACEFUL_RESTART, false);
        _context.router().shutdownGracefully(Router.EXIT_GRACEFUL_RESTART);
    }

    /** <p>Default burst percentage. */
    static final int DEF_BURST_PCT = 10;
    /** <p>Default burst time. */
    static final int DEF_BURST_TIME = 20;

    /**
     * <p>Apply the new rate settings, returning whether they changed.
     *
     * @return true if any rate or share property was staged in the pending
     * changes map, meaning a restart is needed to apply it
     */
    private boolean updateRates() {
        boolean updated = false;
        boolean bwUpdated = false;

        if (_sharePct != null) {
            String old = _context.router().getConfigSetting(Router.PROP_BANDWIDTH_SHARE_PERCENTAGE);
            if ( (old == null) || (!old.equals(_sharePct)) ) {
                changes.put(Router.PROP_BANDWIDTH_SHARE_PERCENTAGE, _sharePct);
                addFormNotice(_t("Updating bandwidth share percentage") + "...", true);
                updated = true;
            }
        }

        // Since burst is now hidden in the gui, set burst to +10% for 20 seconds (prior to 0.9.33)
        // As of 0.9.33, we set strict bandwidth limits. Specified rate is the burst rate,
        // and we set the standard rate to 50KB or 10% lower (whichever is less).
        if ( (_inboundRate != null) && (!_inboundRate.isEmpty()) &&
            !_inboundRate.equals(_context.getProperty(FIFOBandwidthRefiller.PROP_INBOUND_BURST_BANDWIDTH,
                                                      Integer.toString(FIFOBandwidthRefiller.DEFAULT_INBOUND_BURST_BANDWIDTH)))) {
            try {
                float rate = Integer.parseInt(_inboundRate) / 1.024f;
                float kb = DEF_BURST_TIME * rate;
                changes.put(FIFOBandwidthRefiller.PROP_INBOUND_BURST_BANDWIDTH, Integer.toString(Math.round(rate)));
                changes.put(FIFOBandwidthRefiller.PROP_INBOUND_BANDWIDTH_PEAK, Integer.toString(Math.round(kb)));
                rate -= Math.min(rate * DEF_BURST_PCT / 100, 50);
                changes.put(FIFOBandwidthRefiller.PROP_INBOUND_BANDWIDTH, Integer.toString(Math.round(rate)));
            bwUpdated = true;
            } catch (NumberFormatException nfe) {
                addFormError(_t("Invalid bandwidth"));
            }
        }
        if ( (_outboundRate != null) && (!_outboundRate.isEmpty()) &&
            !_outboundRate.equals(_context.getProperty(FIFOBandwidthRefiller.PROP_OUTBOUND_BURST_BANDWIDTH,
                                                       Integer.toString(FIFOBandwidthRefiller.DEFAULT_OUTBOUND_BURST_BANDWIDTH)))) {
            try {
                float rate = Integer.parseInt(_outboundRate) / 1.024f;
                float kb = DEF_BURST_TIME * rate;
                changes.put(FIFOBandwidthRefiller.PROP_OUTBOUND_BURST_BANDWIDTH, Integer.toString(Math.round(rate)));
                changes.put(FIFOBandwidthRefiller.PROP_OUTBOUND_BANDWIDTH_PEAK, Integer.toString(Math.round(kb)));
                rate -= Math.min(rate * DEF_BURST_PCT / 100, 50);
                changes.put(FIFOBandwidthRefiller.PROP_OUTBOUND_BANDWIDTH, Integer.toString(Math.round(rate)));
            bwUpdated = true;
            } catch (NumberFormatException nfe) {
                addFormError(_t("Invalid bandwidth"), true);
            }
        }

        if (bwUpdated) {
            addFormNotice(_t("Updated bandwidth limits"), true);
            updated = true;
        }
        return updated;
    }

}
