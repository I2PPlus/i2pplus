package net.i2p.router.web.helpers;

import java.util.Iterator;
import java.util.Set;
import net.i2p.data.DataHelper;
import net.i2p.data.router.RouterAddress;
import net.i2p.router.Router;
import net.i2p.router.transport.TransportManager;
import net.i2p.router.transport.TransportUtil;
import net.i2p.router.transport.udp.UDPTransport;
import net.i2p.router.web.HelperBase;
import net.i2p.util.Addresses;

/**
 * <p>Helper for network configuration page rendering and form processing.
 * Used for both /config and /confignet pages.
 * @since 0.9.33
 */
public class ConfigNetHelper extends HelperBase {

    /**
     * <p>Creates a new instance of the network configuration helper.
     */
    public ConfigNetHelper() {
        super();
    }

    /** <p>Copied from various private components. */
    final static String PROP_I2NP_NTCP_HOSTNAME = "i2np.ntcp.hostname";
    /** <p>NTCP port property. */
    final static String PROP_I2NP_NTCP_PORT = "i2np.ntcp.port";
    /** <p>NTCP auto port property. */
    final static String PROP_I2NP_NTCP_AUTO_PORT = "i2np.ntcp.autoport";
    /** <p>NTCP auto IP property. */
    final static String PROP_I2NP_NTCP_AUTO_IP = "i2np.ntcp.autoip";

    /**
     * <p>Get the external UDP hostname.
     * @return the configured external host, which may list several entries
     *         separated by commas, semicolons or whitespace; empty if unset
     */
    public String getUdphostname() {
        return _context.getProperty(UDPTransport.PROP_EXTERNAL_HOST, "");
    }

    /**
     * <p>Get the NTCP hostname.
     * @return the configured NTCP host; empty if unset
     */
    public String getNtcphostname() {
        return _context.getProperty(PROP_I2NP_NTCP_HOSTNAME, "");
    }

    /**
     * <p>Get the NTCP port.
     * @return the configured NTCP port, unparsed; empty if unset
     */
    public String getNtcpport() {
        return _context.getProperty(PROP_I2NP_NTCP_PORT, "");
    }

    /**
     * <p>Get the UDP IP address.
     * @return host or "unknown"
     */
    public String getUdpIP() {
        String s = _context.getProperty(TransportUtil.SSU_IPV6_CONFIG);
        String rv;
        if (!"only".equals(s)) {
            rv = _context.getProperty(UDPTransport.PROP_IP);
            if (rv != null)
                return rv;
        }
        if (!"false".equals(s)) {
            rv = _context.getProperty(UDPTransport.PROP_IPV6);
            if (rv != null)
                return rv;
        }
        RouterAddress addr = _context.router().getRouterInfo().getTargetAddress("SSU");
        if (addr != null) {
            rv = addr.getHost();
            if (rv != null)
                return rv;
        }
        addr = _context.router().getRouterInfo().getTargetAddress("NTCP");
        if (addr != null) {
            rv = addr.getHost();
            if (rv != null)
                return rv;
        }
        return _t("unknown");
    }

    /**
     * <p>To reduce confusion caused by NATs, this is the current internal SSU port,
     * not the external port.
     * @return the internal SSU port
     */
    public String getUdpPort() {
        // Since we can't get to UDPTransport.getRequestedPort() from here, just use
        // configured port. If UDPTransport is changed such that the actual port
        // could be different, fix this.
        return getConfiguredUdpPort();
    }

    /**
     * <p>This should always be the actual internal SSU port, as UDPTransport updates
     * the config when it changes.
     * @return the configured SSU port
     */
    public String getConfiguredUdpPort() {
        return _context.getProperty(UDPTransport.PROP_INTERNAL_PORT, "unset");
    }

    /**
     * <p>Get checked attribute for dynamic keys.
     * @return the checked attribute
     */
    public String getDynamicKeysChecked() {
        return getChecked(Router.PROP_DYNAMIC_KEYS);
    }

    /**
     * <p>Get checked attribute for laptop mode.
     * @return the checked attribute
     */
    public String getLaptopChecked() {
        return getChecked(UDPTransport.PROP_LAPTOP_MODE);
    }

    /**
     * <p>Get checked attribute for IPv4 firewalled setting.
     * @return the checked attribute
     * @since 0.9.20
     */
    public String getIPv4FirewalledChecked() {
        return getChecked(TransportUtil.PROP_IPV4_FIREWALLED);
    }

    /**
     * <p>Get checked attribute for IPv6 firewalled setting.
     * @return the checked attribute
     * @since 0.9.28
     */
    public String getIPv6FirewalledChecked() {
        return getChecked(TransportUtil.PROP_IPV6_FIREWALLED);
    }

    /**
     * <p>Get checked attribute for TCP auto port.
     * @param mode the mode to check
     * @return the checked attribute
     */
    public String getTcpAutoPortChecked(int mode) {
        String port = _context.getProperty(PROP_I2NP_NTCP_PORT);
        boolean specified = port != null && !port.isEmpty();
        if ((mode == 1 && specified) ||
            (mode == 2 && !specified))
            return CHECKED;
        return "";
    }

    /**
     * <p>Get checked attribute for TCP auto IP.
     * @param mode the mode to check
     * @return the checked attribute
     */
    public String getTcpAutoIPChecked(int mode) {
        boolean enabled = TransportManager.isNTCPEnabled(_context);
        String hostname = _context.getProperty(PROP_I2NP_NTCP_HOSTNAME);
        boolean specified = hostname != null && !hostname.isEmpty();
        String auto = _context.getProperty(PROP_I2NP_NTCP_AUTO_IP, "true");
        if ((mode == 0 && (!specified) && auto.equals("false") && enabled) ||
            (mode == 1 && specified && auto.equals("false") && enabled) ||
            (mode == 2 && auto.equals("true") && enabled) ||
            (mode == 3 && auto.equals("always") && enabled) ||
            (mode == 4 && !enabled))
            return CHECKED;
        return "";
    }

    /**
     * <p>Get checked attribute for UDP auto IP.
     * @param mode the mode to check
     * @return the checked attribute
     */
    public String getUdpAutoIPChecked(int mode) {
        String hostname = _context.getProperty(UDPTransport.PROP_EXTERNAL_HOST);
        boolean specified = hostname != null && !hostname.isEmpty();
        boolean hidden = _context.router().isHidden();
        String sources = _context.getProperty(UDPTransport.PROP_SOURCES, UDPTransport.DEFAULT_SOURCES);
        if ((mode == 0 && sources.equals("ssu") && !hidden) ||
            (mode == 1 && specified && !hidden) ||
            (mode == 2 && hidden) ||
            (mode == 3 && sources.equals("local,upnp,ssu") && !hidden) ||
            (mode == 4 && sources.equals("local,ssu") && !hidden) ||
            (mode == 5 && sources.equals("upnp,ssu") && !hidden))
            return CHECKED;
        return "";
    }

    /**
     * <p>Whether UPnP is enabled.
     * @return the checked attribute if UPnP is enabled
     */
    public String getUpnpChecked() {
        if (_context.getBooleanPropertyDefaultTrue(TransportManager.PROP_ENABLE_UPNP))
            return CHECKED;
        return "";
    }

    /**
     * <p>Default false, inverse of default true property.
     * @return the checked attribute if UDP is disabled
     * @since 0.8.13
     */
    public String getUdpDisabledChecked() {
        if (!_context.getBooleanPropertyDefaultTrue(TransportManager.PROP_ENABLE_UDP))
            return CHECKED;
        return "";
    }

    /**
     * <p>Default true.
     * @return the checked attribute if UDP is enabled
     * @since 0.9.35
     */
    public String getUdpEnabledChecked() {
        if (_context.getBooleanPropertyDefaultTrue(TransportManager.PROP_ENABLE_UDP))
            return CHECKED;
        return "";
    }

    /**
     * <p>Combined SSU/NTCP
     * Use SSU setting, then NTCP setting, then default.
     * @param mode the IPv6 configuration mode
     * @return the checked attribute for the matching mode
     */
    public String getIPv6Checked(String mode) {
        String s = _context.getProperty(TransportUtil.SSU_IPV6_CONFIG);
        if (s == null) {
            s = _context.getProperty(TransportUtil.NTCP_IPV6_CONFIG);
            if (s == null)
                s = TransportUtil.DEFAULT_IPV6_CONFIG.toConfigString();
        }
        if (s.equals(mode))
            return CHECKED;
        return "";
    }

    /**
     * <p>Get the set of addresses.
     * @return every address the router publishes, including IPv6 but
     *         excluding local and IPv6 temporary addresses
     */
    public Set<String> getAddresses() {
        // exclude local, include IPv6, exclude IPv6 temporary
        return Addresses.getAddresses(false, false, true, false);
    }

    /**
     * <p>Get the HTML for an address selector input.
     * @return the HTML for the address selector
     */
    public String getAddressSelector() {
        Set<String> addrs = getAddresses();
        // isPubliclyRoutable() rejects some IPv6 addresses that getAddresses() allows
        for (Iterator<String> iter = addrs.iterator(); iter.hasNext(); ) {
            byte[] ip = Addresses.getIP(iter.next());
            if (ip == null || !TransportUtil.isPubliclyRoutable(ip, true))
                iter.remove();
        }
        String cs = getUdphostname();
        if (cs.length() > 0) {
            String[] ca = DataHelper.split(cs, "[,; \r\n\t]");
            for (int i = 0; i < ca.length; i++) {
                String c = ca[i];
                if (!c.isEmpty()) {addrs.add(c);}
            }
        }
        StringBuilder buf = new StringBuilder(128);
        buf.append("<input name=\"udpHost1\" type=text size=16");
        String hostname = _context.getProperty(UDPTransport.PROP_EXTERNAL_HOST);
        boolean specified = hostname != null && !hostname.isEmpty();
        if (specified) {
            buf.append(" value=\"").append(hostname).append("\" checked title=\"")
               .append(_t("Delete this value to disable")).append("\"");
        }
        buf.append(" />");
        return buf.toString();
    }

    /**
     * <p>Get the inbound rate as a decimal.
     * @return the inbound rate in kB/s, where kB is 1000 bytes, rounded to a whole number
     */
    public String getInboundRate() {
        return Integer.toString(Math.round(_context.bandwidthLimiter().getInboundKBytesPerSecond() * 1.024f));
    }

    /**
     * <p>Get the outbound rate as a decimal.
     * @return the outbound rate in kB/s, where kB is 1000 bytes, rounded to a whole number
     */
    public String getOutboundRate() {
        return Integer.toString(Math.round(_context.bandwidthLimiter().getOutboundKBytesPerSecond() * 1.024f));
    }

    /**
     * <p>Get the inbound burst rate in bits as a decimal.
     * @return an HTML fragment showing the inbound burst rate in bps alongside
     *         the monthly data transfer it would allow
     */
    public String getInboundBurstRateBits() {
        return kbytesToBits(_context.bandwidthLimiter().getInboundBurstKBytesPerSecond());
    }

    /**
     * <p>Get the outbound burst rate in bits as a decimal.
     * @return an HTML fragment showing the outbound burst rate in bps alongside
     *         the monthly data transfer it would allow
     */
    public String getOutboundBurstRateBits() {
        return kbytesToBits(_context.bandwidthLimiter().getOutboundBurstKBytesPerSecond());
    }

    /**
     * <p>Get the share rate in bits as a decimal.
     * @return an HTML fragment showing the share rate in bps alongside the
     *         monthly data transfer it would allow
     */
    public String getShareRateBits() {
        return kbytesToBits(getShareBandwidth());
    }

    /**
     * <p>Get the share rate in megabits as a decimal.
     * @return the share bandwidth in megabits per second, to two decimal places
     */
    public String getShareRateMegabits() {
        return formatShareRate(getShareBandwidth() / 1024f * 8);
    }

    /**
     * <p>Formats a share rate for the console, carrying the fraction only when the
     * rate has one.
     *
     * <p>The fraction used to be removed by matching the text {@code ".00"} in
     * the formatted output, which is the shape {@code Locale.US} writes. The
     * console formats in the reader's own locale, and a German or Russian
     * console renders the same value with a comma, so the match found nothing
     * and a whole-number share rate was shown as {@code 12,00}. Deciding it on
     * the value works in every locale.
     *
     * @param megabits the share rate in megabits per second
     * @return the rate to show, with two decimals only when it has a fraction
     * @since 0.9.72+
     */
    static String formatShareRate(float megabits) {
        return megabits == Math.floor(megabits) ? String.format("%.0f", megabits)
                                                : String.format("%.02f", megabits);
    }

    /**
     * <p>Convert KB/s to a bit-rate string.
     *
     * @param kbytes the rate in binary kilobytes per second
     * @return the formatted rate and monthly data HTML span
     */
    private String kbytesToBits(float kbytes) {
        return ("<span class=\"net_bwrate\">"
                 + DataHelper.formatSize2Decimal((long) (kbytes * (8 * 1024))) + _t("bps")
                 + "</span><br><span class=\"net_datausage\">"
                 + _t("{0}B maximum data transfer per month", DataHelper.formatSize2Decimal((long) (kbytes * (1024L * 60 * 60 * 24 * 31))))
                 + "</span>");
    }

    /**
     * <p>Get the inbound burst rate as a decimal.
     * @return the inbound burst rate in kB/s, where kB is 1000 bytes, rounded to a whole number
     */
    public String getInboundBurstRate() {
        return Integer.toString(Math.round(_context.bandwidthLimiter().getInboundBurstKBytesPerSecond() * 1.024f));
    }

    /**
     * <p>Get the outbound burst rate as a decimal.
     * @return the outbound burst rate in kB/s, where kB is 1000 bytes, rounded to a whole number
     */
    public String getOutboundBurstRate() {
        return Integer.toString(Math.round(_context.bandwidthLimiter().getOutboundBurstKBytesPerSecond() * 1.024f));
    }

    /**
     * <p>Get the share percentage selection box HTML.
     * @return the select element for the share percentage, with the current
     *         percentage marked as the selected option
     */
    public String getSharePercentageBox() {
        int pct = (int) (100 * _context.router().getSharePercentage());
        StringBuilder buf = new StringBuilder(256);
        buf.append("<select name=\"sharePercentage\">\n");
        boolean found = false;
        for (int i = 90; i >= -10; i -= 10) {
            int val = i;
            if (i == -10) {
                if (found)
                    break;
                else
                    val = pct;
            }
            buf.append("<option value=\"").append(val).append("\" ");
            if (pct == val) {
                buf.append(SELECTED);
                found = true;
            }
            buf.append(">").append(val).append("%</option>\n");
        }
        buf.append("</select>\n");
        return buf.toString();
    }
    /** <p>Default share bandwidth in KBps. */
    public static final int DEFAULT_SHARE_KBPS = 48;

    /**
     * <p>Get the share bandwidth.
     * @return in binary KBytes per second
     */
    public int getShareBandwidth() {
        int irateKBps = _context.bandwidthLimiter().getInboundKBytesPerSecond();
        int orateKBps = _context.bandwidthLimiter().getOutboundKBytesPerSecond();
        if (irateKBps < 0 || orateKBps < 0)
            return DEFAULT_SHARE_KBPS;
        double pct = _context.router().getSharePercentage();
        return (int) (pct * Math.min(irateKBps, orateKBps));
    }
}
