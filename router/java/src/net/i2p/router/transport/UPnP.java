package net.i2p.router.transport;

/**
 * <p>Universal Plug and Play functionality for port forwarding.
 */

import java.io.IOException;
import java.io.Serializable;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.util.Addresses;
import net.i2p.util.Log;
import net.i2p.util.Translate;
import net.i2p.util.ThreadNames;
import org.cybergarage.http.HTTPServer;
import org.cybergarage.http.HTTPServerList;
import org.cybergarage.upnp.Action;
import org.cybergarage.upnp.ActionList;
import org.cybergarage.upnp.Argument;
import org.cybergarage.upnp.ArgumentList;
import org.cybergarage.upnp.ControlPoint;
import org.cybergarage.upnp.Device;
import org.cybergarage.upnp.DeviceList;
import org.cybergarage.upnp.Service;
import org.cybergarage.upnp.ServiceList;
import org.cybergarage.upnp.ServiceStateTable;
import org.cybergarage.upnp.StateVariable;
import org.cybergarage.upnp.UPnPStatus;
import org.cybergarage.upnp.device.DeviceChangeListener;
import org.cybergarage.upnp.event.EventListener;
import org.cybergarage.upnp.ssdp.SSDPNotifySocket;
import org.cybergarage.upnp.ssdp.SSDPNotifySocketList;
import org.cybergarage.upnp.ssdp.SSDPPacket;
import org.cybergarage.upnp.ssdp.SSDPSearchResponseSocket;
import org.cybergarage.upnp.ssdp.SSDPSearchResponseSocketList;
import org.cybergarage.util.Debug;
import org.freenetproject.DetectedIP;
import org.freenetproject.ForwardPort;
import org.freenetproject.ForwardPortCallback;
import org.freenetproject.ForwardPortStatus;

/**
 * <p>Discovers UPnP internet gateways and forwards local ports through them.
 * Public only for command line usage. Not a public API, not for external use.
 * <p>
 * From Freenet SVN (February 2009) along with the org/freenet, org/cybergarage
 * and org/xmlpull trees, modified to remove Freenet-specific code. The glue
 * to I2P is in {@link UPnPManager}, written from scratch.
 * <p>
 * Some code was borrowed from Limewire, see com.limegroup.gnutella.UPnPManager.
 *
 * @see "http://www.upnp.org/"
 * @see "http://en.wikipedia.org/wiki/Universal_Plug_and_Play"
 * @since 0.7.4
 */
public class UPnP extends ControlPoint implements DeviceChangeListener, EventListener {
    /** <p>Logger for UPnP port forwarding. */
    private final Log _log;
    /** <p>The app context. */
    private final I2PAppContext _context;

    /** <p>Some schemas. */
    private static final String ROUTER_DEVICE = "urn:schemas-upnp-org:device:InternetGatewayDevice:1";
    /** <p>UPnP version 1 WAN device type. */
    private static final String WAN_DEVICE = "urn:schemas-upnp-org:device:WANDevice:1";
    /** <p>UPnP version 1 WAN connection device type. */
    private static final String WANCON_DEVICE = "urn:schemas-upnp-org:device:WANConnectionDevice:1";
    /** <p>UPnP version 1 IP connection service type. */
    private static final String WAN_IP_CONNECTION = "urn:schemas-upnp-org:service:WANIPConnection:1";
    /** <p>UPnP version 1 PPP connection service type. */
    private static final String WAN_PPP_CONNECTION = "urn:schemas-upnp-org:service:WANPPPConnection:1";
    /** <p>IGD 2 flavors, since 0.9.34. */
    private static final String ROUTER_DEVICE_2 = "urn:schemas-upnp-org:device:InternetGatewayDevice:2";
    /** <p>UPnP version 2 WAN device type. */
    private static final String WAN_DEVICE_2 = "urn:schemas-upnp-org:device:WANDevice:2";
    /** <p>UPnP version 2 WAN connection device type. */
    private static final String WANCON_DEVICE_2 = "urn:schemas-upnp-org:device:WANConnectionDevice:2";
    /** <p>UPnP version 2 IP connection service type. */
    private static final String WAN_IP_CONNECTION_2 = "urn:schemas-upnp-org:service:WANIPConnection:2";
    /** <p>UPnP IPv6 firewall control service type. */
    private static final String WAN_IPV6_CONNECTION = "urn:schemas-upnp-org:service:WANIPv6FirewallControl:1";

    /**
     * <p>Port mapping lease requested from the gateway, in seconds.
     */
    public static final int LEASE_TIME_SECONDS = 3*60*60;

    /** <p>The WAN device found on the network. */
    private Device _router;
    /** <p>The IPv4 port mapping service in use. */
    private Service _service;
    /** <p>The IPv6 firewall service, if found. */
    private Service _service6;
    /** <p>Other devices found, by unique device name. */
    private final Map<String, Device> _otherUDNs;
    /** <p>Last event variable values, by name. */
    private final Map<String, String> _eventVars;
    /** <p>True if the service lacks automatic port mapping. */
    private volatile boolean _serviceLacksAPM;
    /** <p>True if only permanent leases work on this device. */
    private volatile boolean _permanentLeasesOnly;
    /** <p>Lock guarding the port mapping state. */
    private final Object lock = new Object();
    /** <p>Guess that an upstream NAT defeats our mapping. */
    private volatile boolean thinksWeAreDoubleNatted = false;

    /** <p>List of ports we want to forward. */
    private final Set<ForwardPort> portsToForward;
    /** <p>List of ports we have actually forwarded. */
    private final Set<ForwardPort> portsForwarded;
    /** <p>Callback to call when a forward fails or succeeds. */
    private ForwardPortCallback forwardCallback;

    /** <p>Config key for the console's advanced mode. */
    private static final String PROP_ADVANCED = "routerconsole.advanced";
    /** <p>Config key turning UPnP off entirely. */
    private static final String PROP_IGNORE = "i2np.upnp.ignore";
    /** <p>True to talk to UPnP on the same host as us, probably for testing. */
    private static final boolean ALLOW_SAME_HOST = false;

    /**
     * <p>Starts SSDP discovery and the control HTTP service on the given ports and addresses.
     *
     * @param context the application context supplying the log and the property manager
     * @param ssdpPort the local port to run SSDP discovery on
     * @param httpPort the local port to run the UPnP control HTTP service on
     * @param binds the local addresses to bind the SSDP and HTTP sockets to
     */
    public UPnP(I2PAppContext context, int ssdpPort, int httpPort, InetAddress[] binds) {
        super(ssdpPort, httpPort, binds);
        _context = context;
        _log = _context.logManager().getLog(UPnP.class);
        portsToForward = new HashSet<>();
        portsForwarded = new HashSet<>();
        _otherUDNs = new HashMap<>(4);
        _eventVars = new HashMap<>(4);
    }

    /**
     * <p>Start the UPnP client: register listeners and clear the port mappings.
     * @return true if the control point started successfully
     */
    public synchronized boolean runPlugin() {
        addDeviceChangeListener(this);
        addEventListener(this);
        synchronized(lock) {
            portsToForward.clear();
            portsForwarded.clear();
            _eventVars.clear();
        }
        return super.start();
    }

    /**
     * <p>WARNING - Blocking up to 2 seconds.
     */
    public synchronized void terminate() {
        removeDeviceChangeListener(this);
        removeEventListener(this);
        synchronized(lock) {
            portsToForward.clear();
            _eventVars.clear();
        }
        // this gets spun off in a thread...
        unregisterPortMappings();
        // If we stop too early and we've forwarded multiple ports, the later ones
        // don't get unregistered. The wait is bounded at 2s. It is not under the
        // ports lock above - that lock is released before the unregister call, so an
        // event listener is never parked here - but terminate() is a synchronized
        // method, so the wait does hold this object's monitor: a concurrent
        // runPlugin() waits up to that 2s for it.
        int i = 0;
        while (i++ < 20 && !portsForwarded.isEmpty()) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        // stop() does unsubscribe()
        super.stop();
        synchronized(lock) {
            _router = null;
            _service = null;
            _service6 = null;
            _serviceLacksAPM = false;
            _permanentLeasesOnly = false;
        }
    }

    /**
     * <p>As we only support a single active IGD, and we don't currently have any way
     * to get any IPv6 addresses, this will return at most one IPv4 address.
     * <p>
     * Blocking!!!
     *
     * @return array of length 1 containing an IPv4 address, or null
     */
    public DetectedIP[] getAddress() {
        if (_log.shouldInfo())
            _log.info("Asking UPnP for the external address");
        Service service;
        synchronized(lock) {
            if (!isNATPresent()) {
                if (_log.shouldWarn())
                    _log.warn("No UPnP device found, detection of the external ip address using the plugin has failed");
                return null;
            }
            service = _service;
        }

        final String natAddress = getNATAddress(service);
        if (natAddress == null || natAddress.length() <= 0) {
            if (_log.shouldWarn())
                _log.warn("No external address returned");
            return null;
        }
        DetectedIP result = null;
        try {
            InetAddress detectedIP = externalAddress(natAddress);
            if (detectedIP == null) {
                if (_log.shouldWarn())
                    _log.warn(notAnAddressRow(natAddress));
                return null;
            }

            short status = DetectedIP.NOT_SUPPORTED;
            thinksWeAreDoubleNatted = !TransportUtil.isPubliclyRoutable(detectedIP.getAddress(), false);
            if (_log.shouldWarn())
                _log.warn("UPnP read the NAT address -> " +
                          (thinksWeAreDoubleNatted ? "Behind a double NAT" : "Publicly reachable") +
                          "\n* NAT address: " + natAddress + " * Detected: " + detectedIP);
            // Full Internet only when we forwarded more than one port and the
            // address the gateway gave us is publicly routable.
            if((portsForwarded.size() > 1) && (!thinksWeAreDoubleNatted))
                status = DetectedIP.FULL_INTERNET;

            result = new DetectedIP(detectedIP, status);

            if (_log.shouldWarn())
                _log.warn("Successful UPnP discovery :" + result);

            return new DetectedIP[] { result };
        } catch (UnknownHostException e) {
            _log.error("UPnP external address would not resolve -> Ignoring it" +
                       " * Answer: " + answerSegment(natAddress, ANSWER_MAX), e);
            return null;
        }
    }

    /** <p>Characters of a device-supplied answer one row carries.</p> */
    static final int ANSWER_MAX = 32;

    /**
     * <p>The gateway's answer as an address, or null when it is not a literal
     * address at all.
     * <p>The answer is a string off the wire from the device, and
     * {@link InetAddress#getByName} resolves anything that is not a literal by asking
     * DNS - a clear-net lookup provoked by the gateway, whose answer is then read back
     * as our own external address. A device that reports a name or a placeholder is
     * not telling us where we are reachable, so the answer is refused rather than
     * looked up: {@code localhost} used to resolve to loopback and the router recorded
     * itself as double-NATed because of it.
     *
     * @param natAddress the answer from the device, not null
     * @return the address, or null if the answer is not a literal IPv4 or IPv6 address
     * @throws UnknownHostException if a literal answer would not parse
     * @since 0.9.72+
     */
    static InetAddress externalAddress(String natAddress) throws UnknownHostException {
        if (!Addresses.isIPAddress(Addresses.normalizeHost(natAddress)))
            return null;
        return InetAddress.getByName(natAddress);
    }

    /**
     * <p>The row for an answer that is not an address, naming what the device
     * actually said.
     *
     * @param natAddress the answer from the device, not null
     * @return the row to write, never null
     * @since 0.9.72+
     */
    static String notAnAddressRow(String natAddress) {
        return "UPnP external address is not an IP address -> Ignoring it" +
               " * Answer: " + answerSegment(natAddress, ANSWER_MAX);
    }

    /**
     * <p>The row that names a device the router has found, by the labels a reader
     * uses to tell two gateways apart.
     * <p>The old row wrote the name and the identifier into one sentence with a
     * colon - {@code "UPnP IGD found : Linksys WRT54G UDN: uuid:..."} - so the name
     * rode inside the words and the identifier had no label of its own.
     *
     * @param name the device's friendly name, may be null
     * @param ip the address the device answers from on the LAN, may be null
     * @param udn the device's unique identifier, never null
     * @param lease the lease time the device grants, in seconds, or -1 to leave it off
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String deviceRow(String name, String ip, String udn, int lease) {
        List<String> segs = new ArrayList<>(4);
        if (name != null && !name.isEmpty())
            segs.add("Device: " + name);
        if (ip != null && !ip.isEmpty())
            segs.add("Address: " + ip);
        segs.add("Identifier: " + udn);
        if (lease >= 0)
            segs.add("Lease: " + DataHelper.formatDuration(lease * 1000L));
        return Log.packRow("UPnP device found -> Talking to it", segs);
    }

    /**
     * <p>The row for a second device found while one is already in use.
     *
     * @param name the newly found device's friendly name, may be null
     * @param ip the newly found device's LAN address, may be null
     * @param udn the newly found device's unique identifier, never null
     * @return the row, never null
     * @since 0.9.72+
     */
    static String deviceRow(String name, String ip, String udn) {
        return deviceRow(name, ip, udn, -1);
    }

    /**
     * <p>The setting that pins the router to one of several UPnP devices.
     * <p>The old row buried the key and its value inside a sentence - "To always use
     * X at 192.168.1.1, add the ignore property to advanced configuration and
     * restart" - 111 to 133 columns, and the router wrote it as three separate log
     * events: the finding on one, then one row per device, so one event cost three
     * lines of the log page and named the finding twice over.
     *
     * @param name the device to keep, by its friendly name, may be null
     * @param ip that device's LAN address, may be null
     * @param udn the identifier to put in the setting - the other device's, the one
     *            to ignore, never null
     * @return the row, never null
     * @since 0.9.72+
     */
    static String ignoreRow(String name, String ip, String udn) {
        List<String> segs = new ArrayList<>(3);
        if (name != null && !name.isEmpty())
            segs.add("Keep: " + name);
        if (ip != null && !ip.isEmpty())
            segs.add("Address: " + ip);
        segs.add("Setting: " + PROP_IGNORE + '=' + udn);
        return Log.packRow("Multiple UPnP devices found -> To keep this one, set it", segs);
    }

    /**
     * <p>The row for a device the router has stopped using in favour of a better
     * one - both named, each by its own labels, with the external address each one
     * reported beside it.
     * <p>Hand-joined the row ran 150 columns: the old device's name, its external IP
     * in parentheses, the new device's name, its identifier and its external IP all
     * in one sentence with no separators at all.
     *
     * @param oldName the device being dropped, by friendly name, may be null
     * @param oldIp its LAN address, may be null
     * @param oldExternal the external address it reported, may be null
     * @param name the device being taken up, by friendly name, may be null
     * @param ip its LAN address, may be null
     * @param udn its unique identifier, never null
     * @param extIP the external address it reports, may be null
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String replaceRow(String oldName, String oldIp, String oldExternal, String name,
                             String ip, String udn, String extIP) {
        List<String> segs = new ArrayList<>(7);
        if (oldName != null && !oldName.isEmpty())
            segs.add("Dropped: " + oldName);
        if (oldIp != null && !oldIp.isEmpty())
            segs.add("Dropped address: " + oldIp);
        if (oldExternal != null && !oldExternal.isEmpty())
            segs.add("Dropped external: " + oldExternal);
        if (name != null && !name.isEmpty())
            segs.add("Using: " + name);
        if (ip != null && !ip.isEmpty())
            segs.add("Address: " + ip);
        segs.add("Identifier: " + udn);
        if (extIP != null && !extIP.isEmpty())
            segs.add("External: " + extIP);
        return Log.packRow("A better UPnP device appeared -> Replacing the old one", segs);
    }

    /**
     * <p>A device-supplied answer in the form a row carries it - its first line, so
     * a value holding a line break cannot start a row of its own, bounded to
     * {@code max} characters with the whole length named when anything was dropped.
     *
     * @param natAddress the answer from the device, not null
     * @param max characters to show
     * @return the value to write, never null
     * @since 0.9.72+
     */
    static String answerSegment(String natAddress, int max) {
        int brk = natAddress.indexOf('\n');
        int cr = natAddress.indexOf('\r');
        if (cr >= 0 && (brk < 0 || cr < brk))
            brk = cr;
        String answer = brk >= 0 ? natAddress.substring(0, brk) : natAddress;
        if (answer.length() <= max)
            return answer;
        String suffix = " (" + natAddress.length() + " characters)";
        return answer.substring(0, Math.max(1, max - suffix.length())) + suffix;
    }

    /**
     * <p>Examines a newly discovered device and maps ports when it is a gateway.
     */
    public void deviceAdded(Device dev) {
        if (!dev.hasUDN()) {
            if (_log.shouldInfo())
                _log.info("Bad device, no UDN");
            return;
        }
                String udn = dev.getUDN();
                String name = dev.getFriendlyName();
        if (name == null)
            name = udn;
        String type = dev.getDeviceType();
        boolean isIGD = (ROUTER_DEVICE.equals(type) || ROUTER_DEVICE_2.equals(type)) && dev.isRootDevice();
        name += isIGD ? " IGD" : (' ' + type);
        String ip = getIP(dev);
        if (ip != null)
            name += ' ' + ip;
        if(!isIGD) {
            if (_log.shouldInfo())
                _log.info("UPnP non-IGD device found, ignoring " + name + ' ' + dev.getDeviceType());
            synchronized (lock) {
                _otherUDNs.put(udn, dev);
            }
            return; // ignore non-IGD devices
        }

        boolean ignore = false;
        String toIgnore = _context.getProperty(PROP_IGNORE);
        if (toIgnore != null) {
            String[] ignores = DataHelper.split(toIgnore, "[,; \r\n\t]");
            for (int i = 0; i < ignores.length; i++) {
                if (ignores[i].equals(udn)) {
                    ignore = true;
                    if (_log.shouldWarn())
                        _log.warn("Ignoring by config: " + name + " UDN: " + udn);
                    break;
                }
            }
        }
        Set<String> myAddresses = Addresses.getAddresses(true, true);  // yes local, yes IPv6
        if (!ignore && !ALLOW_SAME_HOST && ip != null && myAddresses.contains(ip)) {
            ignore = true;
            if (_log.shouldWarn())
                _log.warn("Ignoring UPnP on same host: " + name + " UDN: " + udn);
        }

        // IP check
        if (!ignore) {
            SSDPPacket pkt = dev.getSSDPPacket();
            if (pkt != null) {
                String pktIP = pkt.getRemoteAddress();
                if (!stringEquals(ip, pktIP)) {
                    // IPv6 location received over IPv4 is ok, or vice versa
                    boolean v61 = ip != null && ip.contains(":");
                    boolean v62 = pktIP != null && pktIP.contains(":");
                    if (v61 == v62) {
                        // canonicalize
                        byte[] b1 = Addresses.getIP(ip);
                        byte[] b2 = Addresses.getIP(pktIP);
                        if (!DataHelper.eq(b1, b2)) {
                            ignore = true;
                            if (_log.shouldWarn())
                                _log.warn("Ignoring UPnP with IP mismatch: " + name + " UDN: " + udn +
                                          " dev IP " + ip + " pkt IP: " + pktIP);
                        }
                    }
                }
            }
        }

        // Find valid service
        List<Service> services = null;
        Service service = null;
        String extIP = null;
        boolean subscriptionFailed = false;
        if (!ignore) {
            services = discoverService(dev);
            if (services == null) {
                ignore = true;
            } else {
                service = services.get(0);
                // does it have an external IP?
                extIP = getNATAddress(service);
                if (extIP == null) {
                    // this would meet all our qualifications if connected.
                    // subscribe to it, in case it becomes connected.
                    boolean ok = subscribe(service, LEASE_TIME_SECONDS);
                    if (ok) {
                        // we can't trust that events will work even if the subscription succeeded.
                        //ignore = true;
                        if (_log.shouldWarn())
                            _log.warn("UPnP subscribed but ignoring disconnected device " + name + " UDN: " + udn);
                    } else {
                        subscriptionFailed = true;
                        // we can't ignore it, as it won't tell us when it connects
                        if (_log.shouldWarn())
                            _log.warn("Failed subscription to disconnected device " + name + " UDN: " + udn);
                    }
                } else {
                    if (_log.shouldWarn())
                        _log.warn("UPnP found device " + name + " UDN: " + udn + " with external IP: " + extIP);
                }
            }
        }

        ForwardPortCallback fpc = null;
        Map<ForwardPort, ForwardPortStatus> removeMap = null;
        synchronized(lock) {
            if (ignore) {
                _otherUDNs.put(udn, dev);
                return;
            }
            if (_router != null && _service != null) {
                if (udn.equals(_router.getUDN())) // oops
                    return;
                ignore = true;
                String curIP = null;
                if (extIP != null) {
                    curIP = getNATAddress(_service);
                    if (curIP == null) {
                        // new one is better
                        ignore = false;
                    } else {
                        byte[] cur = Addresses.getIP(curIP);
                        byte[] ext = Addresses.getIP(extIP);
                        if (cur != null && ext != null &&
                            TransportUtil.isPubliclyRoutable(ext, false) &&
                            !TransportUtil.isPubliclyRoutable(cur, false)) {
                            // new one is better
                            ignore = false;
                        }
                    }
                    if (!ignore) {
                        // new one is better
                        String oldname = _router.getFriendlyName();
                        String oldudn = _router.getUDN();
                        String oldip = getIP(_router);
                        _log.logAlways(Log.WARN, deviceRow(name, ip, udn));
                        _log.logAlways(Log.WARN, ignoreRow(name, ip, oldudn));
                        _log.logAlways(Log.WARN, ignoreRow(oldname, oldip, udn));
                    }
                }
                if (ignore) {
                    // this meets all our qualifications, but we already have one.
                    // subscribe to it, in case ours goes away
                    String oldname = _router.getFriendlyName();
                    String oldudn = _router.getUDN();
                    String oldip = getIP(_router);
                    _log.logAlways(Log.WARN, deviceRow(name, ip, udn));
                    _log.logAlways(Log.WARN, ignoreRow(name, ip, oldudn));
                    _log.logAlways(Log.WARN, ignoreRow(oldname, oldip, udn));
                    _otherUDNs.put(udn, dev);
                    if (!subscriptionFailed) {
                        boolean ok = subscribe(service);
                        if (_log.shouldInfo()) {
                            if (ok)
                                _log.info("Subscribed to additional device " + name + " UDN: " + udn);
                            else
                                _log.info("Failed subscription to additional device " + name + " UDN: " + udn);
                        }
                    }
                    return;
                } else {
                            String oldudn = _router.getUDN();
                    if (_log.shouldWarn()) {
                        String oldname = _router.getFriendlyName();
                        if (oldname == null)
                            oldname = "";
                        oldname += " IGD";
                        String oldip = getIP(_router);
                        if (oldip != null)
                            oldname += ' ' + oldip;
                        _log.warn(replaceRow(oldname, oldip, curIP, name, ip, udn, extIP));
                    }
                    _otherUDNs.put(oldudn, _router);
                }
                if (!portsForwarded.isEmpty()) {
                    fpc = forwardCallback;
                    removeMap = new HashMap<>(portsForwarded.size());
                    for (ForwardPort port : portsForwarded) {
                        ForwardPortStatus fps = new ForwardPortStatus(ForwardPortStatus.DEFINITE_FAILURE,
                                                                      "UPnP device changed",
                                                                      port.portNumber);
                        removeMap.put(port, fps);
                    }
                }
                portsForwarded.clear();
            }

            // We have found the device we need
            _otherUDNs.remove(udn);
            _eventVars.clear();
            _router = dev;
            _service = service;
            if (services.size() > 1)
                _service6 = services.get(1);
            _permanentLeasesOnly = false;
        }
        if (fpc != null)
            fpc.portForwardStatus(removeMap);

        if (_log.shouldWarn())
            _log.warn(deviceRow(name, ip, udn, dev.getLeaseTime()));

        if (!subscriptionFailed) {
            for (Service svc : services) {
                boolean ok = subscribe(svc);
                if (_log.shouldInfo()) {
                    if (ok)
                        _log.info("Subscribed to " + svc.getServiceType() + " on device " + name);
                    else
                        _log.info("Failed subscription to " + svc.getServiceType() + " on device " + name);
                }
            }
        }

        registerPortMappings();
    }

    /** <p>Adds the port mappings the router needs. */
    private void registerPortMappings() {
        Set<ForwardPort> ports;
        synchronized(lock) {
            ports = new HashSet<>(portsForwarded);
        }
        if (ports.isEmpty())
            return;
        registerPorts(ports);
    }

    /**
     * <p>Traverses the structure of the router device looking for the port mapping service.
     * The first Service will be the IPv4 Service.
     * The second Service, if present, will be the IPv6 Service.
     *
     * @param router the root device of the discovered UPnP router, whose device tree is
     *               searched for a WAN connection device
     * @return a list of one (IPv4) or two (IPv4 then IPv6) services, or null if no WAN
     *         connection device was found
     */
    private List<Service> discoverService(Device router) {
            for (Device current : router.getDeviceList()) {
                String type = current.getDeviceType();
                if (!(WAN_DEVICE.equals(type) || WAN_DEVICE_2.equals(type)))
                    continue;

                DeviceList l = current.getDeviceList();
                for (int i=0;i<current.getDeviceList().size();i++) {
                    Device current2 = l.getDevice(i);
                    type = current2.getDeviceType();
                    if (!(WANCON_DEVICE.equals(type) || WANCON_DEVICE_2.equals(type)))
                        continue;

                    Service service = current2.getService(WAN_IP_CONNECTION_2);
                    if (service == null) {
                        service = current2.getService(WAN_IP_CONNECTION);
                        if (service == null) {
                            service = current2.getService(WAN_PPP_CONNECTION);
                            if (service == null && _log.shouldWarn())
                                    _log.warn("No recognized connection type on device " +
                                              _router.getFriendlyName() + " -> Cannot use it");
                        }
                    }
                    if (service != null) {
                        Service svc2 = current2.getService(WAN_IPV6_CONNECTION);
                        if (svc2 != null) {
                            List<Service> rv = new ArrayList<>(2);
                            rv.add(service);
                            rv.add(svc2);
                            return rv;
                        }
                        return Collections.singletonList(service);
                    }
                }
            }

        return null;
    }

    /**
     * <p>Tries one port mapping on the service.
     *
     * @param protocol tcp or udp
     * @param port the external port
     * @param description the mapping name shown on the device
     * @param fp the forward port request
     * @return true if the mapping was added
     */
    private boolean tryAddMapping(String protocol, int port, String description, ForwardPort fp) {
        if (_log.shouldWarn())
            _log.warn("Registering a port mapping for " + port + "/" + protocol + " IPv" + (fp.isIP6 ? '6' : '4'));
        int nbOfTries = 0;
        final int maxTries = fp.isIP6 ? 1 : 3;
        boolean isPortForwarded = false;
        while ((!_serviceLacksAPM) && nbOfTries++ < maxTries) {
            //isPortForwarded = addMapping(protocol, port, "I2P " + description, fp);
            isPortForwarded = addMapping(protocol, port, description, fp);
            if(isPortForwarded || _serviceLacksAPM)
                break;
            if (++nbOfTries >= maxTries)
                break;
            try {
                Thread.sleep(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (_log.shouldWarn())
            _log.warn("UPnP port mapping -> " + (isPortForwarded ? "Forwarded" : "Failed") +
                      " * Attempts: " + nbOfTries);
        return isPortForwarded;
    }

    /**
     * <p>Remove all active port mappings.
     */
    public void unregisterPortMappings() {
        Set<ForwardPort> ports;
        synchronized(lock) {
            ports = new HashSet<>(portsForwarded);
        }
        if (ports.isEmpty())
            return;
        this.unregisterPorts(ports);
    }

    /**
     * <p>Drops a departed device and un-maps every port it had held.
     */
    public void deviceRemoved(Device dev ){
        if (!dev.hasUDN())
            return;
                String udn = dev.getUDN();
        if (_log.shouldWarn())
            _log.warn("UPnP device removed : " + dev.getFriendlyName() + " UDN: " + udn);
        ForwardPortCallback fpc = null;
        Map<ForwardPort, ForwardPortStatus> removeMap = null;
        boolean runSearch = false;
        synchronized (lock) {
            _otherUDNs.remove(udn);
            if (_router == null) return;
            // I2P this wasn't working
            String type = dev.getDeviceType();
                if ((ROUTER_DEVICE.equals(type) || ROUTER_DEVICE_2.equals(type)) &&
               dev.isRootDevice() &&
               stringEquals(_router.getFriendlyName(), dev.getFriendlyName()) &&
               stringEquals(_router.getUDN(), udn)) {
                if (_log.shouldWarn())
                    _log.warn("UPnP IGD device removed : " + dev.getFriendlyName());
                runSearch = true;
                _router = null;
                _service = null;
                _service6 = null;
                _eventVars.clear();
                _serviceLacksAPM = false;
                _permanentLeasesOnly = false;
                if (!portsForwarded.isEmpty()) {
                    fpc = forwardCallback;
                    removeMap = new HashMap<>(portsForwarded.size());
                    for (ForwardPort port : portsForwarded) {
                        ForwardPortStatus fps = new ForwardPortStatus(ForwardPortStatus.DEFINITE_FAILURE,
                                                                      "UPnP device removed",
                                                                      port.portNumber);
                        removeMap.put(port, fps);
                    }
                }
                portsForwarded.clear();
            }
        }
        if (fpc != null) {
            fpc.portForwardStatus(removeMap);
        }
        if (runSearch) {
            retryOtherDevices();
            search();
        }
    }

    /**
     * <p>EventListener callback -
     * unused for now - supported in miniupnpd as of 1.1.
     */
    public void eventNotifyReceived(String uuid, long seq, String varName, String value) {
        if (uuid == null || varName == null || value == null)
            return;
        if (varName.length() > 128 || value.length() > 128)
            return;
        String old = null;
        Device newdev = null;
        synchronized(lock) {
            if(_eventVars.size() >= 20 && !_eventVars.containsKey(varName)) {
                if (_log.shouldDebug())
                    _log.debug("Ignoring event from " + uuid + ": " + varName + " changed to " + value);
                return;
            }
            if (_service == null || !uuid.equals(_service.getSID())) {
                if (varName.equals("ConnectionStatus") && value.equals("Connected")) {
                    newdev = SIDtoDevice(uuid);
                    if (newdev == null && _log.shouldDebug())
                        _log.debug("Can't map event SID " + uuid + " to device");
                }
                if (newdev == null) {
                    if (_log.shouldDebug())
                        _log.debug("Ignoring event from " + uuid + ": " + varName + " changed to " + value);
                    return;
                }
            }
            if (newdev == null)
                old = _eventVars.put(varName, value);
        }
        if (newdev != null) {
            if (_log.shouldWarn())
                _log.warn("Possibly promoting device on connected event: " + newdev.getUDN());
            deviceAdded(newdev);
            return;
        }

        // The following four variables are "evented":
        // PossibleConnectionTypes: {Unconfigured IP_Routed IP_Bridged}
        // ConnectionStatus: {Unconfigured Connecting Connected PendingDisconnect Disconnecting Disconnected}
        // ExternalIPAddress: string
        // PortMappingNumberOfEntries: int
        if (!value.equals(old)) {
            if (_log.shouldDebug())
                _log.debug("Event: " + varName + " changed from " + old + " to " + value);
            if (varName.equals("ConnectionStatus") && "Connected".equals(old)) {
                if (_log.shouldWarn())
                    _log.warn("Device connection change to: " + value + ", starting search");
                retryOtherDevices();
                search();
            }
        }
        // call callback...
    }

    /**
     * <p>The device holding a service with the given subscription ID.
     * @param sid non-null
     * @return device or null
     * @since 0.9.46
     */
    private Device SIDtoDevice(String sid) {
        synchronized (lock) {
            for (Device dev : _otherUDNs.values()) {
                String type = dev.getDeviceType();
                boolean isIGD = (ROUTER_DEVICE.equals(type) || ROUTER_DEVICE_2.equals(type)) && dev.isRootDevice();
                if (!isIGD)
                    continue;
                List<Service> services = discoverService(dev);
                if (services == null)
                    continue;
                for (Service service : services) {
                    if (sid.equals(service.getSID()))
                        return dev;
                }
            }
        }
        return null;
    }

    /**
     * <p>Go through the other devices, try re-adding them.
     * @since 0.9.46
     */
    private void retryOtherDevices() {
        int sz = _otherUDNs.size();
        if (sz <= 0)
            return;
        if (_log.shouldWarn())
            _log.warn("Device change, retrying " + sz + " other devices");
                List<Device> others = new ArrayList<>(sz);
        synchronized (lock) {
            others.addAll(_otherUDNs.values());
        }
        for (Device dev : others) {
            deviceAdded(dev);
        }
    }

    /**
     * <p>The addresses we want to bind to.
     *
     * @return the local addresses
     * @since 0.9.46, public since 0.9.55 for HTTPServerList
     */
    public static Set<String> getLocalAddresses() {
        // older miniupnpd will send ipv6 ssdp search response to ipv4 address,
        // but newer ones won't. So we need to bind to an ipv6 address
        // to get his ipv6 address so we can bind to OUR ipv6 address
        // for a port forward when miniupnpd is configured for "secure".
        // local, no loopback, ipv6, no temp. ipv6
        Set<String> addrs = Addresses.getAddresses(true, false, true, false);
        // see TransportManager.startListening()
        for (Iterator<String> iter = addrs.iterator(); iter.hasNext(); ) {
            String addr = iter.next();
            byte[] ip = Addresses.getIP(addr);
            if (ip == null || TransportUtil.isPubliclyRoutable(ip, true))
                iter.remove();
        }
        return addrs;
    }

    /**
     * <p>Update the SSDPSearchResponseSocketList,
     * SSDPNotifySocketList, and HTTPServerList every time.
     * Otherwise, we are just listening on the interfaces that were present when started.
     *
     * @since 0.9.46
     */
    private void updateInterfaces() {
        Set<String> addrs = getLocalAddresses();
        Set<String> oldaddrs = new HashSet<>(addrs.size());

        // protect against list mod in super.stop()
        synchronized(this) {
            // we do this one first because we can detect failure before adding
            HTTPServerList hlist = getHTTPServerList();
            for (Iterator<HTTPServer> iter = hlist.iterator(); iter.hasNext(); ) {
                HTTPServer skt = iter.next();
                String addr = skt.getBindAddress();
                int slash = addr.indexOf('/');
                if (slash >= 0)
                    addr = addr.substring(slash + 1);
                int pct = addr.indexOf('%');
                if (pct > 0)
                    addr = addr.substring(0, pct);
                if (!addrs.contains(addr)) {
                    iter.remove();
                    skt.close();
                    skt.stop();
                    if (_log.shouldWarn())
                        _log.warn("Closed HTTP server socket: " + addr);
                } else if (_log.shouldDebug()) {
                    _log.debug("Retained HTTP server socket: " + addr);
                }
                oldaddrs.add(addr);
            }
            for (Iterator<String> iter = addrs.iterator(); iter.hasNext(); ) {
                String addr = iter.next();
                if (!oldaddrs.contains(addr)) {
                    HTTPServer socket = new HTTPServer();
                    boolean ok = socket.open(addr, getHTTPPort());
                    if (ok) {
                        socket.addRequestListener(this);
                        socket.start();
                        hlist.add(socket);
                        if (_log.shouldWarn())
                            _log.warn("Added HTTP server socket: " + addr);
                    } else {
                        // so we don't attempt to add to the other lists below
                        iter.remove();
                        if (_log.shouldWarn())
                            _log.warn("Failed to open new HTTP server socket: " + addr);
                    }
                }
            }

            oldaddrs.clear();
            SSDPSearchResponseSocketList list = getSSDPSearchResponseSocketList();
            for (Iterator<SSDPSearchResponseSocket> iter = list.iterator(); iter.hasNext(); ) {
                SSDPSearchResponseSocket skt = iter.next();
                String addr = skt.getLocalAddress();
                int pct = addr.indexOf('%');
                if (pct > 0)
                    addr = addr.substring(0, pct);
                if (!addrs.contains(addr)) {
                    iter.remove();
                    skt.setControlPoint(null);
                    skt.close();
                    skt.stop();
                    if (_log.shouldWarn())
                        _log.warn("Closed SSDP search response socket: " + addr);
                } else if (_log.shouldDebug()) {
                    _log.debug("Retained SSDP search response socket: " + addr);
                }
                oldaddrs.add(addr);
            }
            for (String addr : addrs) {
                if (!oldaddrs.contains(addr)) {
                    // TODO this calls open() in constructor, fails silently
                    SSDPSearchResponseSocket socket = new SSDPSearchResponseSocket(addr, getSSDPPort());
                    socket.setControlPoint(this);
                    socket.start();
                    list.add(socket);
                    if (_log.shouldWarn())
                        _log.warn("Added SSDP search response socket: " + addr);
                }
            }

            oldaddrs.clear();
            SSDPNotifySocketList nlist = getSSDPNotifySocketList();
            for (Iterator<SSDPNotifySocket> iter = nlist.iterator(); iter.hasNext(); ) {
                SSDPNotifySocket skt = iter.next();
                String addr = skt.getLocalAddress();
                int pct = addr.indexOf('%');
                if (pct > 0)
                    addr = addr.substring(0, pct);
                if (!addrs.contains(addr)) {
                    iter.remove();
                    skt.setControlPoint(null);
                    skt.close();
                    skt.stop();
                    if (_log.shouldWarn())
                        _log.warn("Closed SSDP notify socket: " + addr);
                } else if (_log.shouldDebug()) {
                    _log.debug("Retained SSDP notify socket: " + addr);
                }
                oldaddrs.add(addr);
            }
            for (String addr : addrs) {
                if (!oldaddrs.contains(addr)) {
                    try {
                        SSDPNotifySocket socket = new SSDPNotifySocket(addr);
                        socket.setControlPoint(this);
                        socket.start();
                        nlist.add(socket);
                        if (_log.shouldWarn())
                            _log.warn("Added SSDP notify socket: " + addr);
                    } catch (IOException ioe) {
                        if (_log.shouldWarn())
                            _log.warn("Opening SSDP notify socket failed -> Trying next address" +
                                      " * Address: " + addr + Log.errorWords(ioe));
                    }
                }
            }

            if (_log.shouldDebug())
                _log.debug("Current sockets:\n* HTTP: " + hlist +
                           "\n* Search response: " + list + "\n* Notify: " + nlist);
        }
    }

    /**
     * <p>We override {@link #search()} to update the SSDPSearchResponseSocketList,
     * SSDPNotifySocketList, and HTTPServerList every time.
     * Otherwise, we are just listening on the interfaces that were present when started.
     *
     * @since 0.9.46
     */
    @Override
    public void search() {
        updateInterfaces();
        super.search();
    }

    /**
     * <p>Compare two strings, either of which could be null.
     *
     * @param a the first string, or null
     * @param b the second string, or null
     * @return true if both are null, or if a is non-null and equal to b
     */
    private static boolean stringEquals(String a, String b) {
        if (a != null)
            return a.equals(b);
        return b == null;
    }

    /**
     * <p>Whether we are behind an UPnP-enabled NAT/router.
     * @return true if a device and service were found
     */
    private boolean isNATPresent() {
        synchronized(lock) {
            return _router != null && _service != null;
        }
    }

    /**
     * <p>Queries the external IPv4 address, blocking on the control action.
     *
     * @param service non-null
     * @return the external IPv4 address the NAT thinks we have.  Null if we can't find it.
     */
    private String getNATAddress(Service service) {
        Action getIP = service.getAction("GetExternalIPAddress");
        if(getIP == null || !getIP.postControlAction())
            return null;

        Argument a = getIP.getOutputArgumentList().getArgument("NewExternalIPAddress");
        if (a == null)
            return null;
        String rv = a.getValue();
        // I2P some devices return 0.0.0.0 when not connected
        if ("0.0.0.0".equals(rv) || rv == null || rv.length() <= 0)
            return null;
        return rv;
    }

    /**
     * <p>The reported upstream bit rate in bits per second. Blocking.
     * @return the reported upstream bit rate in bits per second. -1 if it's not available. Blocking.
     */
    private int getUpstreamMaxBitRate() {
        Service service;
        synchronized(lock) {
            if(!isNATPresent() || thinksWeAreDoubleNatted)
                return -1;
            service = _service;
        }

        Action getIP = service.getAction("GetLinkLayerMaxBitRates");
        if(getIP == null || !getIP.postControlAction())
            return -1;

        Argument a = getIP.getOutputArgumentList().getArgument("NewUpstreamMaxBitRate");
        if (a == null)
            return -1;
        try {
            return Integer.parseInt(a.getValue());
        } catch (NumberFormatException nfe) {
            return -1;
        }
    }

    /**
     * <p>The reported downstream bit rate in bits per second. Blocking.
     * @return the reported downstream bit rate in bits per second. -1 if it's not available. Blocking.
     */
    private int getDownstreamMaxBitRate() {
        Service service;
        synchronized(lock) {
            if(!isNATPresent() || thinksWeAreDoubleNatted)
                return -1;
            service = _service;
        }

        Action getIP = service.getAction("GetLinkLayerMaxBitRates");
        if(getIP == null || !getIP.postControlAction())
            return -1;

        Argument a = getIP.getOutputArgumentList().getArgument("NewDownstreamMaxBitRate");
        if (a == null)
            return -1;
        try {
            return Integer.parseInt(a.getValue());
        } catch (NumberFormatException nfe) {
            return -1;
        }
    }

    /**
     * <p>Append the service state table HTML to the buffer; for debug output only.
     *
     * @param serv the service whose state variables are listed
     * @param sb the buffer to append the HTML list to
     */
    private static void listStateTable(Service serv, StringBuilder sb) {
        ServiceStateTable table;
        try {
            table = serv.getServiceStateTable();
        } catch (RuntimeException e) {
            // getSCPDNode() returns null,
            // NPE at org.cybergarage.upnp.Service.getServiceStateTable(Service.java:526)
            sb.append(" : no state");
            return;
        }
        sb.append("<ul><small>");
        for(int i=0; i<table.size(); i++) {
            StateVariable current = table.getStateVariable(i);
            sb.append("<li>").append(DataHelper.escapeHTML(current.getName()))
              .append(" : \"").append(DataHelper.escapeHTML(current.getValue()))
              .append("\"</li>");
        }
        sb.append("</small></ul>");
    }

    /**
     * <p>Append the action's arguments as an HTML list to the buffer; for debug output only.
     *
     * @param action the action whose argument names are listed
     * @param sb the buffer to append the HTML list to
     */
    private static void listActionsArguments(Action action, StringBuilder sb) {
        ArgumentList ar = action.getArgumentList();
        sb.append("<ol>");
        for(int i=0; i<ar.size(); i++) {
            Argument argument = ar.getArgument(i);
            if(argument == null ) continue;
            sb.append("<li><small>argument : ").append(DataHelper.escapeHTML(argument.getName()))
              .append("</small></li>");
        }
        sb.append("</ol>");
    }

    /**
     * <p>Append all actions of the service as an HTML list to the buffer; for debug output
     * only. Each action's arguments are listed as well.
     *
     * @param service the service whose action list is dumped
     * @param sb the buffer to append the HTML list to
     */
    private static void listActions(Service service, StringBuilder sb) {
        ActionList al = service.getActionList();
        sb.append("<ul>");
        for(int i=0; i<al.size(); i++) {
            Action action = al.getAction(i);
            if(action == null ) continue;
            sb.append("<li>").append(DataHelper.escapeHTML(action.getName()));
            listActionsArguments(action, sb);
            sb.append("</li>");
        }
        sb.append("</ul>");
    }

    /**
     * <p>A blocking {@link #toString()}. That's interesting.
     * Cache the last ArgumentList to speed it up some.
     * Count on {@link #listSubServices(Device, StringBuilder)} to call multiple
     * combinations of arguments so we don't get old data.
     */
    private String _lastAction;
    /** <p>Service of the last failed action, for the log. */
    private Service _lastService;
    /** <p>Arguments of the last failed action, for the log. */
    private ArgumentList _lastArgumentList;
    /** <p>Lock for building the debug strings. */
    private final Object toStringLock = new Object();

    /**
     * <p>Formats a failed action for the log.
     *
     * @param action the action name
     * @param arg the argument name
     * @param serv the service called
     * @return the formatted text
     */
    private String toString(String action, String arg, Service serv) {
        synchronized(toStringLock) {
            if ((!action.equals(_lastAction)) ||
                (!serv.equals(_lastService)) ||
                _lastArgumentList == null) {
                Action getIP = serv.getAction(action);
                if(getIP == null || !getIP.postControlAction()) {
                    _lastAction = null;
                    return null;
                }
                _lastAction = action;
                _lastService = serv;
                _lastArgumentList = getIP.getOutputArgumentList();
            }
            Argument a = _lastArgumentList.getArgument(arg);
            if (a == null)
                return "";
            String rv = a.getValue();
            return DataHelper.escapeHTML(rv);
        }
    }

        /** <p>Largest unsigned 32 bit value, for lease durations. */
        private static final long UINT_MAX = (1L << 32) - 1;

    /**
     * <p>Fetch a UPnP service status variable as a number.
     *
     * @param action the action to invoke, e.g. GetCommonLinkProperties
     * @param arg the output argument holding the value
     * @param serv the service to query
     * @return the value formatted with {@link DataHelper#formatSize2Decimal(long)}, or
     *         the raw text if it is not a number, prefixed with "&gt; " when the raw
     *         value is 2^32 - 1, the largest the device counter can hold; null if the
     *         action failed, "" if the argument is missing
     * @since 0.9.34
     */
    private String toLong(String action, String arg, Service serv) {
        String rv = toString(action, arg, serv);
        if (rv != null && !rv.isEmpty()) {
            try {
                long l = Long.parseLong(rv);
                rv = DataHelper.formatSize2Decimal(l);
                                // spec says roll over to 0 but mine doesn't
                                if (l == UINT_MAX)
                                    rv = "&gt; " + rv;
            } catch (NumberFormatException nfe) { /* ignored */ }
        }
        return rv;
    }

    /**
     * <p>Fetch a UPnP service status variable as a duration.
     *
     * @param action the action to invoke, e.g. GetStatusInfo
     * @param arg the output argument holding the value
     * @param serv the service to query
     * @return the value, given in seconds, formatted as a duration, or the raw text if
     *         it is not a number; null if the action failed, "" if the argument is
     *         missing
     * @since 0.9.34
     */
    private String toTime(String action, String arg, Service serv) {
        String rv = toString(action, arg, serv);
        if (rv != null && !rv.isEmpty()) {
            try {
                long l = Long.parseLong(rv);
                rv = DataHelper.formatDuration2(l * 1000);
            } catch (NumberFormatException nfe) { /* ignored */ }
        }
        return rv;
    }

    /**
     * <p>Fetch a UPnP service status variable as a boolean.
     *
     * @param action the action to invoke, e.g. GetFirewallStatus
     * @param arg the output argument holding the value
     * @param serv the service to query
     * @return "true" if the value is exactly "1", "false" for anything else, including a
     *         failed action or a missing argument
     * @since 0.9.34
     */
    private String toBoolean(String action, String arg, Service serv) {
        String rv = toString(action, arg, serv);
        return Boolean.toString("1".equals(rv));
    }

    /**
     * <p>Lists a device's services in the debug output.
     *
     * @param dev the device to list
     * @param sb where the text is appended
     */
    private void listSubServices(Device dev, StringBuilder sb) {
        ServiceList sl = dev.getServiceList();
        if (sl.isEmpty())
            return;
        sb.append("<ul>\n");
        for(int i=0; i<sl.size(); i++) {
            Service serv = sl.getService(i);
            if(serv == null) continue;
            sb.append("<li>").append(_t("Service")).append(": ");
            // NOTE: Group all toString() of common actions together
            // to avoid excess fetches, since toString() caches.
            String type = serv.getServiceType();
            if("urn:schemas-upnp-org:service:WANCommonInterfaceConfig:1".equals(type)){
                sb.append(_t("WAN Common Interface Configuration"));
                sb.append("<ul><li>").append(_t("Status")).append(": ")
                  .append(toString("GetCommonLinkProperties", "NewPhysicalLinkStatus", serv));
                sb.append("<li>").append(_t("Type")).append(": ")
                  .append(toString("GetCommonLinkProperties", "NewWANAccessType", serv));
                sb.append("<li>").append(_t("Upstream")).append(": ")
                  .append(toLong("GetCommonLinkProperties", "NewLayer1UpstreamMaxBitRate", serv)).append("bps");
                sb.append("<li>").append(_t("Downstream")).append(": ")
                  .append(toLong("GetCommonLinkProperties", "NewLayer1DownstreamMaxBitRate", serv)).append("bps");
                if (_context.getBooleanProperty(PROP_ADVANCED)) {
                    // don't bother translating
                    sb.append("<li>").append("Sent: ")
                      .append(toLong("GetTotalBytesSent", "NewTotalBytesSent", serv)).append('B');
                    sb.append("<li>").append("Received: ")
                      .append(toLong("GetTotalBytesReceived", "NewTotalBytesReceived", serv)).append('B');
                    sb.append("<li>").append("Sent packets: ")
                      .append(toLong("GetTotalPacketsSent", "NewTotalPacketsSent", serv));
                    sb.append("<li>").append("Received packets: ")
                      .append(toLong("GetTotalPacketsReceived", "NewTotalPacketsReceived", serv));
                }
            }else if(WAN_PPP_CONNECTION.equals(type)){
                sb.append(_t("WAN PPP Connection"));
                sb.append("<ul><li>").append(_t("Status")).append(": ")
                  .append(toString("GetStatusInfo", "NewConnectionStatus", serv));
                sb.append("<li>").append(_t("Uptime")).append(": ")
                   .append(toTime("GetStatusInfo", "NewUptime", serv));
                sb.append("<li>").append(_t("Type")).append(": ")
                  .append(toString("GetConnectionTypeInfo", "NewConnectionType", serv));
                sb.append("<li>").append(_t("Upstream")).append(": ")
                  .append(toLong("GetLinkLayerMaxBitRates", "NewUpstreamMaxBitRate", serv)).append("bps");
                sb.append("<li>").append(_t("Downstream")).append(": ")
                  .append(toLong("GetLinkLayerMaxBitRates", "NewDownstreamMaxBitRate", serv)).append("bps");
                sb.append("<li>").append(_t("External IP")).append(": ")
                  .append(toString("GetExternalIPAddress", "NewExternalIPAddress", serv));
            }else if("urn:schemas-upnp-org:service:Layer3Forwarding:1".equals(type)){
                sb.append(_t("Layer 3 Forwarding"));
                sb.append("<ul><li>").append(_t("Default Connection Service")).append(": ")
                  .append(toString("GetDefaultConnectionService", "NewDefaultConnectionService", serv));
            } else if(WAN_IP_CONNECTION.equals(type) || WAN_IP_CONNECTION_2.equals(type)) {
                sb.append(_t("WAN IP Connection"));
                sb.append("<ul><li>").append(_t("Status")).append(": ")
                  .append(toString("GetStatusInfo", "NewConnectionStatus", serv));
                sb.append("<li>").append(_t("Uptime")).append(": ")
                   .append(toTime("GetStatusInfo", "NewUptime", serv));
                String error = toString("GetStatusInfo", "NewLastConnectionError", serv);
                if (error != null && !error.isEmpty() && !error.equals("ERROR_NONE"))
                    sb.append("<li>").append("Last Error").append(": ").append(error);
                sb.append("<li>").append(_t("Type")).append(": ")
                  .append(toString("GetConnectionTypeInfo", "NewConnectionType", serv));
                sb.append("<li>").append(_t("External IP")).append(": ")
                  .append(toString("GetExternalIPAddress", "NewExternalIPAddress", serv));
            } else if(WAN_IPV6_CONNECTION.equals(type)) {
                sb.append("WAN IPv6 Connection");
                sb.append("<ul><li>").append("Firewall Enabled").append(": ")
                  .append(toBoolean("GetFirewallStatus", "FirewallEnabled", serv));
                sb.append("<li>").append("Pinhole Allowed").append(": ")
                   .append(toBoolean("GetFirewallStatus", "InboundPinholeAllowed", serv));
            }else if("urn:schemas-upnp-org:service:WANEthernetLinkConfig:1".equals(type)){
                sb.append(_t("WAN Ethernet Link Configuration"));
                sb.append("<ul><li>").append(_t("Status")).append(": ")
                  .append(toString("GetEthernetLinkStatus", "NewEthernetLinkStatus", serv));
            } else {
                sb.append(DataHelper.escapeHTML(type)).append("<ul>");
            }
            if (_context.getBooleanProperty(PROP_ADVANCED)) {
                sb.append("<li>Actions");
                listActions(serv, sb);
                sb.append("</li><li>States");
                listStateTable(serv, sb);
                sb.append("</li>");
            }
            sb.append("</ul>\n");
        }
        sb.append("</ul>\n");
    }

    /**
     * <p>Lists a device and its children in the debug output.
     *
     * @param prefix the indentation for this level
     * @param dev the device to list
     * @param sb where the text is appended
     */
    private void listSubDev(String prefix, Device dev, StringBuilder sb){
                if (prefix == null) {
            sb.append("<p><b>").append(_t("Found Device")).append(":</b> ");
        } else {
            sb.append("<li>").append(_t("Subdevice")).append(": ");
        }
        sb.append(DataHelper.escapeHTML(dev.getFriendlyName()));
                if (prefix == null) {
            String ip = getIP(dev);
            if (ip != null)
                sb.append("<br>IP: ").append(ip);
            String udn = dev.getUDN();
            if (udn != null) {
                sb.append("<br>UDN: ").append(DataHelper.escapeHTML(udn));
                sb.append("<br>");
                sb.append(_t("To disable this device, add {0} to advanced configuration and restart.",
                          '"' + PROP_IGNORE + '=' + DataHelper.escapeHTML(udn) + '"'));
            }
        }
        listSubServices(dev, sb);

        DeviceList dl = dev.getDeviceList();
        if (dl.isEmpty())
            return;
        sb.append("<ul>\n");
        for(int j=0; j<dl.size(); j++) {
            Device subDev = dl.getDevice(j);
            if(subDev == null) continue;
            listSubDev(dev.getFriendlyName(), subDev, sb);
        }
        sb.append("</ul>\n");
    }

    /**
     * <p>Warning: slow.
     *
     * @return an HTML fragment describing the discovered devices and the forwarded ports
     */
    public String renderStatusHTML() {
        final StringBuilder sb = new StringBuilder();
        sb.append("<h3 id=upnp>").append(_t("UPnP Status")).append("</h3><div id=upnpscan>");

        Device router;
        Service service;
        synchronized(lock) {
            if (!_otherUDNs.isEmpty()) {
                sb.append("<b>");
                sb.append(_t("Disabled UPnP Devices"));
                sb.append(":</b>");
                List<Map.Entry<String, Device>> other = new ArrayList<>(_otherUDNs.entrySet());
                Collections.sort(other, new UDNComparator());
                boolean found = false;
                for (Map.Entry<String, Device> e : other) {
                    String udn = e.getKey();
                    Device dev = e.getValue();
                String baseName = dev.getFriendlyName();
                if (baseName == null)
                    baseName = udn;
                String type = dev.getDeviceType();
                boolean isIGD = (ROUTER_DEVICE.equals(type) || ROUTER_DEVICE_2.equals(type)) && dev.isRootDevice();
                if (!isIGD && !_context.getBooleanProperty(PROP_ADVANCED))
                    continue;
                if (!found) {
                    found = true;
                    sb.append("<ul>");
                }
                StringBuilder nameBuf = new StringBuilder(128);
                nameBuf.append(baseName);
                nameBuf.append(isIGD ? " IGD" : " ").append(type);
                String ip = getIP(dev);
                if (ip != null)
                    nameBuf.append(' ').append(ip);
                String name = nameBuf.toString();
                    sb.append("<li>").append(DataHelper.escapeHTML(name));
                    sb.append("<br>UDN: ").append(DataHelper.escapeHTML(udn))
                      .append("</li>");
                }
                if (found)
                    sb.append("</ul>");
                else
                    sb.append(" none");
            }
            if (!isNATPresent()) {
                sb.append("<p>");
                sb.append(_t("UPnP has not found any UPnP-aware, compatible device on your LAN."));
                return sb.toString();
            }
            router = _router;
            service = _service;
        }
        listSubDev(null, router, sb);
        String addr = getNATAddress(service);
        sb.append("<p>");
        if (addr != null)
            sb.append(_t("The current external IP address reported by UPnP is {0}", DataHelper.escapeHTML(addr)));
        else
            sb.append(_t("The current external IP address is not available."));
        int downstreamMaxBitRate = getDownstreamMaxBitRate();
        int upstreamMaxBitRate = getUpstreamMaxBitRate();
        if(downstreamMaxBitRate > 0)
            sb.append("<br>").append(_t("UPnP reports the maximum downstream bit rate is {0}bits/sec", DataHelper.formatSize2Decimal(downstreamMaxBitRate)));
        if(upstreamMaxBitRate > 0)
            sb.append("<br>").append(_t("UPnP reports the maximum upstream bit rate is {0}bits/sec", DataHelper.formatSize2Decimal(upstreamMaxBitRate)));
        synchronized(lock) {
            for(ForwardPort port : portsToForward) {
                sb.append("<br>");
                if (port.isIP6) {
                    sb.append("IPv6 ");
                    sb.append(((IPv6ForwardPort) port).getIP()).append(' ');
                } else {
                    sb.append("IPv4 ");
                    if (addr != null)
                        sb.append(DataHelper.escapeHTML(addr)).append(' ');
                }
                if(portsForwarded.contains(port))
                    // {0} is TCP or UDP
                    // {1,number,#####} prevents 12345 from being output as 12,345 in the English locale.
                    // If you want the digit separator in your locale, translate as {1}.
                    sb.append(_t("{0} port {1,number,#####} was successfully forwarded by UPnP.", protoToString(port.protocol), port.portNumber));
                else
                    sb.append(_t("{0} port {1,number,#####} was not forwarded by UPnP.", protoToString(port.protocol), port.portNumber));
            }
        }

        sb.append("</p></div>");
        return sb.toString();
    }

    /**
     * <p>Compare based on friendly name of the device.
     * @since 0.9.46
     */
    private static class UDNComparator implements Comparator<Map.Entry<String, Device>>, Serializable {
        /** <p>Orders UPnP devices by their unique name. */
        private UDNComparator() {}

        /**
         * <p>Compare the two devices by friendly name.
         */
        public int compare(Map.Entry<String, Device> l, Map.Entry<String, Device> r) {
            Device ld = l.getValue();
            Device rd = r.getValue();
                        String ls = ld.getFriendlyName();
            if (ls == null)
                ls = ld.getUDN();
                        String rs = rd.getFriendlyName();
            if (rs == null)
                rs = rd.getUDN();
            return Collator.getInstance().compare(ls, rs);
        }
    }

    /**
     * <p>This always requests that the external port == the internal port, for now.
     * Blocking!
     *
     * @param protocol "TCP" or "UDP", as the device expects it
     * @param port the port to open, used for both the external and the internal port
     * @param description text the device shows next to the mapping
     * @param fp the port to forward; isIP6 selects the IPv4 or IPv6 service
     * @return true if the NAT accepted the mapping; false if there is no NAT, no
     *         matching service, or the device rejected the action
     */
    private boolean addMapping(String protocol, int port, String description, ForwardPort fp) {
        Service service;
        synchronized(lock) {
            if(!isNATPresent() || _router == null) {
                _log.error("Cannot add port mapping -> No NAT device available * Present: " + isNATPresent() + " * Router: " + _router);
                return false;
            }
            service = fp.isIP6 ? _service6 : _service;
        }
        if (service == null) {
            if (_log.shouldWarn())
                _log.warn("No service for IPv" + (fp.isIP6 ? '6' : '4'));
            return false;
        }
        if (fp.isIP6)
            return addMappingV6(service, port, (IPv6ForwardPort) fp);
        else
            return addMappingV4(service, protocol, port, description, fp);
    }

    /**
     * <p>This always requests that the external port == the internal port, for now.
     * Blocking!
     *
     * @param service the WAN IPv4 connection service to send the action to
     * @param protocol "TCP" or "UDP", as the device expects it
     * @param port the port to open, used for both the external and the internal port
     * @param description text the device shows next to the mapping
     * @param fp the port being forwarded; added to the forwarded set on success
     * @return true if the device accepted the AddPortMapping action; false if
     *         the device has no such action or rejects the request
     * @since 0.9.50 split out from above
     */
    private boolean addMappingV4(Service service, String protocol, int port, String description, ForwardPort fp) {
        Action add = service.getAction("AddPortMapping");
        if(add == null) {
                    if (_serviceLacksAPM) {
            if (_log.shouldWarn())
                _log.warn("UPnP device has no AddPortMapping action");
            } else {
            _serviceLacksAPM = true;
            _log.logAlways(Log.WARN, "UPnP device does not support port forwarding");
            }
            return false;
        }

        add.setArgumentValue("NewRemoteHost", "");
        add.setArgumentValue("NewExternalPort", port);
        // bugfix, see below for details
        String intf = _router.getInterfaceAddress();
        String us = getOurAddress(intf);
        if (_log.shouldWarn() && !us.equals(intf))
            _log.warn("Requesting port forward to " + us + ':' + port +
                      " when cybergarage wanted " + intf);
        add.setArgumentValue("NewInternalClient", us);
        add.setArgumentValue("NewInternalPort", port);
        add.setArgumentValue("NewProtocol", protocol);
        add.setArgumentValue("NewPortMappingDescription", description);
        add.setArgumentValue("NewEnabled","1");
                // 3 hours
                // MUST be longer than max RI republish which is 52 minutes
        int leaseTime = _permanentLeasesOnly ? 0 : LEASE_TIME_SECONDS;
        add.setArgumentValue("NewLeaseDuration", leaseTime);

        boolean rv = add.postControlAction();
        if(rv) {
            synchronized(lock) {
                portsForwarded.add(fp);
            }
        }

        int level = rv ? Log.INFO : Log.WARN;
        if (_log.shouldLog(level)) {
            StringBuilder buf = new StringBuilder();
            buf.append("AddPortMapping result for ").append(protocol).append(" port ").append(port);
            // Not sure which of these has the good info
            UPnPStatus status = add.getStatus();
            if (status != null)
                buf.append(" Status: ").append(status.getCode()).append(' ').append(status.getDescription());
            status = add.getControlStatus();
            if (status != null)
                buf.append(" ControlStatus: ").append(status.getCode()).append(' ').append(status.getDescription());
            _log.log(level, buf.toString());
        }

        // TODO if port is busy, retry with wildcard external port ??
        // from spec:
        // 402 Invalid Args See UPnP Device Architecture section on Control.
        // 501 Action Failed See UPnP Device Architecture section on Control.
        // 715 WildCardNotPermittedInSrcIP The source IP address cannot be wild-carded
        // 716 WildCardNotPermittedInExtPort The external port cannot be wild-carded
        // 718 ConflictInMappingEntry The port mapping entry specified conflicts with a mapping assigned previously to another client
        // 724 SamePortValuesRequired Internal and External port values must be the same
        // 725 OnlyPermanentLeasesSupported The NAT implementation only supports permanent lease times on port mappings
        // 726 RemoteHostOnlySupportsWildcard RemoteHost must be a wildcard and cannot be a specific IP address or DNS name
        // 727 ExternalPortOnlySupportsWildcard ExternalPort must be a wildcard and cannot be a specific port value

        // TODO return error code and description for display

        if (!rv) {
            UPnPStatus status = add.getControlStatus();
            if (status != null) {
                int controlStatus = status.getCode();
                if (controlStatus == 725) {
                    if (_log.shouldWarn())
                        _log.warn("UPnP device supports permanent leases only");
                    _permanentLeasesOnly = true;
                        }
                    }
        }

        return rv;
    }

    /**
     * <p>This always requests that the external port == the internal port, for now.
     * Blocking!
     *
     * @param service WANIPv6FirewallControl
     * @param port the port to open a pinhole for
     * @param fp the IPv6 port to forward; its address and protocol are sent, and its UID
     *           is updated with the value the device returns
     * @return true if the device accepted the AddPinhole action; false if it
     *         does not support pinholing or rejects the request
     * @since 0.9.50
     */
    private boolean addMappingV6(Service service, int port, IPv6ForwardPort fp) {
        Action add = service.getAction("AddPinhole");
        if (add == null) {
            if (_log.shouldWarn())
                _log.warn("UPnP device does not support pinholing");
            return false;
        }
        String ip = fp.getIP();
        add.setArgumentValue("RemoteHost", "");
        add.setArgumentValue("RemotePort", 0);
        add.setArgumentValue("InternalClient", ip);
        add.setArgumentValue("InternalPort", port);
        add.setArgumentValue("Protocol", fp.protocol);
        // permanent leases aren't supported by miniupnpd anyway
        add.setArgumentValue("LeaseTime", LEASE_TIME_SECONDS);
        int uid = fp.getUID();
        if (uid < 0) {
            uid = getNewUID();
            fp.setUID(uid);
        }
        add.setArgumentValue("UniqueID", uid);

        // I2P - bind the POST socket to the given IP if we're sending to IPv6
        boolean rv;
        String hisIP = service.getRootDevice().getLocation(true);
        if (hisIP != null && hisIP.contains(":")) {
            rv = add.postControlAction(ip);
        } else {
            // this probably won't work if security is enabled
            rv = add.postControlAction();
        }
        if (rv) {
            // In cases where the RemoteHost, RemotePort, InternalPort, InternalClient and Protocol are the same than
            // an existing pinhole, but LeaseTime is different, the device MUST extend the existing pinhole's lease time
            // and return the UniqueID of the existing pinhole.
            Argument a = add.getOutputArgumentList().getArgument("UniqueID");
            if (a != null) {
                try {
                    int newuid = Integer.parseInt(a.getValue());
                    if (newuid != uid) {
                        if (_log.shouldDebug())
                            _log.debug(Log.packRow("Updating the pinhole UID from " + uid +
                                                   " to " + newuid,
                                                   "Forward: " + forwardLabel(fp)));
                        fp.setUID(newuid);
                    }
                } catch (NumberFormatException nfe) { /* ignored */ }
            }
            synchronized(lock) {
                portsForwarded.add(fp);
            }
        }
        int level = rv ? Log.INFO : Log.WARN;
        if (_log.shouldLog(level)) {
            StringBuilder buf = new StringBuilder();
            buf.append("AddPinhole result for ").append(fp.toString());
            UPnPStatus status = add.getStatus();
            if (status != null)
                buf.append(" Status: ").append(status.getCode()).append(' ').append(status.getDescription());
            status = add.getControlStatus();
            if (status != null)
                buf.append(" ControlStatus: ").append(status.getCode()).append(' ').append(status.getDescription());
            _log.log(level, buf.toString());
        }

        // 606 Action not authorized

        return rv;
    }

    /**
     * <p>65536 isn't a lot, so check for dups.
     *
     * @return 0 - 65535
     * @since 0.9.50
     */
    private int getNewUID() {
        synchronized(lock) {
            while(true) {
                int rv = _context.random().nextInt(65536);
                boolean dup = false;
                for (ForwardPort fp : portsToForward) {
                    if (fp.isIP6 && ((IPv6ForwardPort) fp).getUID() == rv) {
                        dup = true;
                        break;
                    }
                }
                if (!dup)
                    return rv;
            }
        }
    }

    /**
     * <p>The local IP of the device.
     * @param dev non-null
     * @return The local IP of the device (NOT the external IP) or null
     * @since 0.9.34
     */
    private static String getIP(Device dev) {
        // see ControlRequest.setRequestHost()
        String rv = null;
        String him = dev.getURLBase();
        if (him != null && !him.isEmpty()) {
            try {
                URI url = new URI(him);
                rv = url.getHost();
            } catch (URISyntaxException use) { /* ignored */ }
        }
        if (rv == null) {
            him = dev.getLocation();
            if (him != null && !him.isEmpty()) {
                try {
                    URI url = new URI(him);
                    rv = url.getHost();
                } catch (URISyntaxException use) { /* ignored */ }
            }
        }
        if (rv != null && rv.startsWith("[") && rv.endsWith("]"))
            rv = rv.substring(1, rv.length() - 1);
        return rv;
    }

    /**
     * <p>Bug fix:
     * If the SSDP notify or search response sockets listen on more than one interface,
     * cybergarage can get our IP address wrong, and then we send the wrong one
     * to the UPnP device, which will reject it if it enforces strict addressing.
     * <p>
     * For example, if we have interfaces 192.168.1.1 and 192.168.2.1, we could
     * get a response from 192.168.1.99 on the 192.168.2.1 interface, but when
     * we send something to 192.168.1.99 it will go out the 192.168.1.1 interface
     * with a request to forward to 192.168.2.1.
     * <p>
     * So return the address of ours that is closest to his.
     *
     * @param deflt the address to fall back to, normally the interface address
     *              cybergarage picked; it is also considered as a candidate
     * @return our address or deflt on failure
     * @since 0.8.8
     */
    private String getOurAddress(String deflt) {
        String rv = deflt;
        Device router;
        synchronized(lock) {
            router = _router;
        }
        if (router == null)
            return rv;
        String hisIP = getIP(router);
        if (hisIP == null)
            return rv;
        try {
            byte[] hisBytes = InetAddress.getByName(hisIP).getAddress();
            if (hisBytes.length != 4)
                return deflt;
            long hisLong = DataHelper.fromLong(hisBytes, 0, 4);
            long distance = Long.MAX_VALUE;

            // loop through all our IP addresses, including the default, and
            // return the one closest to the router's IP
            Set<String> myAddresses = Addresses.getAddresses(true, false);  // yes local, no IPv6
            myAddresses.add(deflt);
            for (String me : myAddresses) {
                if (me.startsWith("127.") || me.equals("0.0.0.0"))
                    continue;
                try {
                    byte[] myBytes = InetAddress.getByName(me).getAddress();
                    long myLong = DataHelper.fromLong(myBytes, 0, 4);
                    long newDistance = myLong ^ hisLong;
                    if (newDistance < distance) {
                        rv = me;
                        distance = newDistance;
                    }
                } catch (UnknownHostException uhe) { /* ignored */ }
            }
        } catch (UnknownHostException uhe) { /* ignored */ }
        return rv;
    }

    /**
     * <p>Removes a mapping through the matching NAT service, blocking on the action.
     *
     * @param protocol "TCP" or "UDP", as the device expects it
     * @param port the external port to close
     * @param fp the port being un-forwarded; isIP6 selects the IPv4 or IPv6 service
     * @param noLog true to suppress the log message about the result
     * @return true if the mapping was removed; false if there is no NAT or no
     *         matching service for the address family
     */
    private boolean removeMapping(String protocol, int port, ForwardPort fp, boolean noLog) {
        Service service;
        synchronized(lock) {
            if(!isNATPresent()) {
                                if (_log.shouldWarn()) {
                    _log.warn("Cannot remove port mapping -> No NAT device available * Present: " + isNATPresent() + " * Router: " + _router);
                }
                return false;
            }
            service = fp.isIP6 ? _service6 : _service;
        }
        if (service == null) {
            if (_log.shouldInfo())
                _log.info("No service for IPv" + (fp.isIP6 ? '6' : '4'));
            return false;
        }
        if (fp.isIP6)
            return removeMappingV6(service, protocol, port, (IPv6ForwardPort) fp, noLog);
        else
            return removeMappingV4(service, protocol, port, fp, noLog);
    }

    /**
     * <p>Removes an IPv4 port mapping.
     *
     * @param service the WAN IPv4 connection service to send the action to
     * @param protocol "TCP" or "UDP", as the device expects it
     * @param port the external port to close
     * @param fp the port being un-forwarded; dropped from the forwarded set either way
     * @param noLog true to suppress the log message about the result
     * @return true if the device accepted the DeletePortMapping action; false
     *         if it has no such action or rejects the request
     * @since 0.9.50 split out from above
     */
    private boolean removeMappingV4(Service service, String protocol, int port, ForwardPort fp, boolean noLog) {
        Action remove = service.getAction("DeletePortMapping");
        if(remove == null) {
            if (_log.shouldWarn()) {
            _log.warn("UPnP device has no DeletePortMapping action");
            }
            return false;
        }

        // remove.setArgumentValue("NewRemoteHost", "");
        remove.setArgumentValue("NewExternalPort", port);
        remove.setArgumentValue("NewProtocol", protocol);

        boolean retval = remove.postControlAction();
        synchronized(lock) {
            portsForwarded.remove(fp);
        }

        int level = retval ? Log.INFO : Log.WARN;
        if (!noLog && _log.shouldLog(level)) {
            if (retval)
                _log.log(level, "UPnP: Removed IPv4 mapping for "+fp.name+" "+port+" / "+protocol);
            else
                _log.log(level, "UPnP: Failed to remove IPv4 mapping for "+fp.name+" "+port+" / "+protocol);
        }
        return retval;
    }

    /**
     * <p>Removes an IPv6 port mapping.
     *
     * @param service the WANIPv6FirewallControl service to send the action to
     * @param protocol unused, the pinhole is identified by its unique ID
     * @param port unused, the pinhole is identified by its unique ID
     * @param fp the IPv6 port being un-forwarded; a negative UID means nothing to remove
     * @param noLog true to suppress the log message about the result
     * @return true if the device accepted the DeletePinhole action; false if it
     *         does not support pinholing or rejects the request
     * @since 0.9.50
     */
    private boolean removeMappingV6(Service service, String protocol, int port, IPv6ForwardPort fp, boolean noLog) {
        int uid = fp.getUID();
        if (uid < 0)
            return false;
        Action remove = service.getAction("DeletePinhole");
        if (remove == null) {
            if (_log.shouldWarn()) {
            _log.warn("UPnP device has no DeletePinhole action");
            }
            return false;
        }
        remove.setArgumentValue("UniqueID", uid);
        // I2P - bind the POST socket to the given IP if we're sending to IPv6
        boolean retval;
        String hisIP = service.getRootDevice().getLocation(true);
        if (hisIP != null && hisIP.contains(":")) {
            String ip = fp.getIP();
            retval = remove.postControlAction(ip);
        } else {
            retval = remove.postControlAction();
        }
        synchronized(lock) {
            portsForwarded.remove(fp);
        }

        int level = retval ? Log.INFO : Log.WARN;
        if (!noLog && _log.shouldLog(level)) {
            if (retval) {
                _log.log(level, "UPnP: Removed IPv6 mapping for " + fp);
            } else {
                StringBuilder buf = new StringBuilder();
                buf.append("UPnP: Failed to remove IPv6 mapping for ").append(fp.toString());
                UPnPStatus status = remove.getStatus();
                if (status != null)
                    buf.append(" Status: ").append(status.getCode()).append(' ').append(status.getDescription());
                status = remove.getControlStatus();
                if (status != null)
                    buf.append(" ControlStatus: ").append(status.getCode()).append(' ').append(status.getDescription());
                _log.log(level, buf.toString());
            }
        }
        return retval;
    }

    /**
     * <p>Registers a callback when the given ports change.
     * non-blocking.
     * @param ports non-null
     * @param cb the callback replaced; replacing a different one is logged as an
     * error, and may be null to unregister
     */
    public void onChangePublicPorts(Set<ForwardPort> ports, ForwardPortCallback cb) {
        Set<ForwardPort> portsToDumpNow = null;
        Set<ForwardPort> portsToForwardNow = null;
        if (_log.shouldInfo())
            _log.info("UPnP forwarding " + ports.size() + " ports");
        synchronized(lock) {
            if(forwardCallback != null && forwardCallback != cb && cb != null) {
                _log.error("UPnP replaced an already registered forward port callback -> Using the new callback");
            }
            forwardCallback = cb;
            if (portsToForward.isEmpty()) {
                portsToForward.addAll(ports);
                portsToForwardNow = ports;
                portsToDumpNow = null;
            } else if(ports.isEmpty()) {
                portsToDumpNow = portsToForward;
                portsToForward.clear();
                portsToForwardNow = null;
            } else {
                portsToForwardNow = new HashSet<>();
                // Some ports to keep, some ports to dump
                // Ports in ports but not in portsToForwardNow we must forward
                // Ports in portsToForwardNow but not in ports we must dump
                for(ForwardPort port: ports) {
                                        // Always add, since we now have a 3 hour lease duration,
                                        // so we have to keep refreshing the lease.
                    // If not in portsForwarded, it wasn't successful, try again
                        // We have forwarded it, and it should be forwarded, cool.
                        // Big problem here, if firewall resets, we don't know it.
                        // Do we need to re-forward anyway? or poll the router?
                    //} else {
                        // Needs forwarding
                        portsToForwardNow.add(port);
                    //}
                }
                for(ForwardPort port : portsToForward) {
                    if(ports.contains(port)) {
                        // Should be forwarded, has been forwarded, cool.
                        if (port.isIP6) {
                            // copy over uid and expiration from existing
                            ports.remove(port);
                            ports.add(port);
                            portsToForwardNow.remove(port);
                            portsToForwardNow.add(port);
                            if (_log.shouldWarn())
                                _log.warn("Retaining: " + port);
                        }
                    } else {
                        boolean keep = false;
                        if (port.isIP6) {
                            // Don't dump old ipv6 immediately if deprecated
                            IPv6ForwardPort v6port = (IPv6ForwardPort) port;
                            long now = _context.clock().now();
                            long exp = v6port.getExpiration();
                            if (exp > 0) {
                                keep = exp > now;
                                if (_log.shouldDebug()) {
                                    if (keep)
                                           _log.debug(Log.packRow("Deprecated address not expired" +
                                                                  " -> Continuing the forward",
                                                                  "Forward: " + forwardLabel(v6port)));
                                    else
                                           _log.debug(Log.packRow("Deprecated address expired" +
                                                                  " -> Stopping the forward",
                                                                  "Forward: " + forwardLabel(v6port)));
                                }
                            } else {
                                try {
                                    Inet6Address v6addr = (Inet6Address) InetAddress.getByName(v6port.getIP());
                                    // Addresses caches the result, so don't use isDeprecated(), it may not be current
                                    if (Addresses.isTemporary(v6addr)) {
                                        v6port.setExpiration(now + 24*60*60*1000L);
                                        keep = true;
                                        if (_log.shouldWarn())
                                            _log.warn(Log.packRow("Address now deprecated" +
                                                                  " -> Continuing the forward for 24h",
                                                                  "Forward: " + forwardLabel(v6port)));
                                    }
                                } catch (UnknownHostException uhe) { /* ignored */ }
                            }
                            if (keep) {
                                // copy over uid and expiration from existing
                                ports.add(port);
                                portsToForwardNow.remove(port);
                                portsToForwardNow.add(port);
                            }
                        }

                        if (!keep) {
                            // Needs dropping
                            if (portsToDumpNow == null) portsToDumpNow = new HashSet<>();
                            portsToDumpNow.add(port);
                        }
                    }
                }
                portsToForward.clear();
                portsToForward.addAll(ports);
            }
            if(_router == null) {
                if (_log.shouldWarn())
                    _log.warn("No UPnP router available to update");
                return; // When one is found, we will do the forwards
            }
        }
        if(portsToDumpNow != null && !portsToDumpNow.isEmpty())
            unregisterPorts(portsToDumpNow);
        // call all the time, as it renews subsriptions also.
        registerPorts(portsToForwardNow);
    }

        /**
         * <p>Names a firewall protocol number.
         *
         * @param p the protocol number
         * @return tcp, udp, or the number itself
         */
        private static String protoToString(int p) {
        if(p == ForwardPort.PROTOCOL_UDP_IPV4)
            return "UDP";
        if(p == ForwardPort.PROTOCOL_TCP_IPV4)
            return "TCP";
        return "?";
    }

    /**
     * <p>The port mapping a log row names: the protocol and the external port, and
     * for an IPv6 forward the address the mapping sits on.
     * <p>The full {@code ForwardPort} rendering adds the service name, the pinhole
     * UID and an absolute expiry, and those columns put the five forwarding rows at
     * 110 to 128 characters - past the end of the log page - with an epoch stamp no
     * reader can turn into an age.
     *
     * @param port the mapping to name
     * @return the label for a log row, never null
     * @since 0.9.72+
     */
    private static String forwardLabel(ForwardPort port) {
        String proto = protoToString(port.protocol);
        if (port.isIP6)
            return "IPv6 " + proto + " forward on " + ((IPv6ForwardPort) port).getIP() +
                   ':' + port.portNumber;
        return proto + " forward on port " + port.portNumber;
    }

    /** <p>The UPnP operation thread numbers, harvested back when an operation finishes. */
    private static final ThreadNames.Pool _threadNames = new ThreadNames.Pool();

    /**
     * <p>Runs port registration in a background thread; postControlAction() can take many seconds,
     * especially if it's failing, and
     * {@link #onChangePublicPorts(Set, ForwardPortCallback)} may be called from threads
     * we don't want to slow down.
     *
     * @param portsToForwardNow the ports to ask the device to forward, or null to renew
     *                          subscriptions only, then exit
     */
    private void registerPorts(Set<ForwardPort> portsToForwardNow) {
        if (_serviceLacksAPM && portsToForwardNow != null) {
                    if (_log.shouldWarn()) {
            _log.warn("UPnP device does not support port forwarding");
            }
            Map<ForwardPort, ForwardPortStatus> map =
            new HashMap<>(portsToForwardNow.size());
            for (ForwardPort port : portsToForwardNow) {
            ForwardPortStatus fps = new ForwardPortStatus(ForwardPortStatus.DEFINITE_FAILURE,
                                                                      "UPnP device does not support port forwarding",
                                                                      port.portNumber);
            map.put(port, fps);
            }
            forwardCallback.portForwardStatus(map);
            return;
        }
        if (_log.shouldInfo()) {
            if (portsToForwardNow != null)
                _log.info("Starting thread to forward " + portsToForwardNow.size() + " ports");
            else
                _log.info("Starting thread to renew subscriptions");
        }
        _threadNames.i2pThread(new RegisterPortsThread(portsToForwardNow), "UPnPOpnr").start();
    }

    /**
     * <p>This also renews all subscriptions.
     */
    private class RegisterPortsThread implements Runnable {
        /** <p>The ports to add mappings for. */
        private final Set<ForwardPort> portsToForwardNow;

        /**
         * <p>Registration thread handling the given ports.
         *
         * @param ports if null, renew subscriptions only, then exit.
         */
        public RegisterPortsThread(Set<ForwardPort> ports) {
            portsToForwardNow = ports;
        }

        /**
         * <p>Claim the port mappings and report the results.
         */
        public void run() {
            // This renews the subscriptions for all services on all devices
            renewSubscriberService(LEASE_TIME_SECONDS);
            if (portsToForwardNow == null)
                return;
            Map<ForwardPort, ForwardPortStatus> map =
                new HashMap<>(portsToForwardNow.size());
            for(ForwardPort port : portsToForwardNow) {
                String proto = protoToString(port.protocol);
                ForwardPortStatus fps;
                if (proto.length() <= 1) {
                    fps = new ForwardPortStatus(ForwardPortStatus.DEFINITE_FAILURE, "Protocol not supported", port.portNumber);
                } else if(tryAddMapping(proto, port.portNumber, port.name, port)) {
                    fps = new ForwardPortStatus(ForwardPortStatus.MAYBE_SUCCESS, "Port apparently forwarded by UPnP", port.portNumber);
                } else {
                    fps = new ForwardPortStatus(ForwardPortStatus.PROBABLE_FAILURE, "UPnP port forwarding apparently failed", port.portNumber);
                }
                if (port.isIP6) {
                    // Don't report result if deprecated
                    IPv6ForwardPort v6port = (IPv6ForwardPort) port;
                    if (v6port.getExpiration() > 0) {
                        if (_log.shouldDebug())
                            _log.debug(Log.packRow("Not reporting a result for a deprecated forward" +
                                                   " -> " + fps.reasonString,
                                                   "Forward: " + forwardLabel(v6port)));
                        continue;
                    }
                }
                map.put(port, fps);
            }
            forwardCallback.portForwardStatus(map);
        }
    }

    /**
     * <p>
     * Runs port unregistration in a background thread; postControlAction() can take many seconds,
     * especially if it's failing,
     * and onChangePublicPorts() may be called from threads we don't want to slow down,
     * so throw this in a thread.
     *
     * @param portsToForwardNow the ports to ask the device to stop forwarding, non-null
     */
    private void unregisterPorts(Set<ForwardPort> portsToForwardNow) {
        if (_log.shouldInfo())
            _log.info("Starting thread to un-forward " + portsToForwardNow.size() + " ports");
        _threadNames.i2pThread(new UnregisterPortsThread(portsToForwardNow), "UPnPClsr").start();
    }

    /** <p>Removes our port mappings on a thread. */
    private class UnregisterPortsThread implements Runnable {
        /** <p>The mappings to remove. */
        private final Set<ForwardPort> portsToForwardNow;

        /**
         * <p>Collects the ports this thread is to un-forward.
         *
         * @param ports the ports to un-forward
         */
        public UnregisterPortsThread(Set<ForwardPort> ports) {
            portsToForwardNow = ports;
        }

        /**
         * <p>Un-forward the pending ports.
         */
        public void run() {
            for(ForwardPort port : portsToForwardNow) {
                String proto = protoToString(port.protocol);
                if (proto.length() <= 1)
                    // Ignore, we've already complained about it
                    continue;
                removeMapping(proto, port.portNumber, port, false);
            }
        }
    }

    /**
     * <p>IPv6-specific port forwarding configuration.
     * Extended to store the requested IP to be forwarded.
     * @since 0.9.50
     */
    static class IPv6ForwardPort extends ForwardPort {
        /** <p>The external IP address we mapped. */
        private final String _ip;
        /** <p>Device id of the mapping, -1 if unknown. */
        private int _uid = -1;
        /** <p>When the mapping lease expires. */
        private long _expires;

        /**
         * <p>Port forwarding entry for the given IPv6 address.
         *
         * @param name the tunnel description to show in the UPnP device's port mapping
         * @param protocol the IP protocol number to forward
         * @param port the port number to forward
         * @param ip the IPv6 address being forwarded, non-null
         */
        public IPv6ForwardPort(String name, int protocol, int port, String ip) {
            super(name, true, protocol, port);
            if (ip == null)
                throw new IllegalArgumentException();
            _ip = ip;
        }

        /**
         * <p>The forwarded IPv6 address.
         * @return the IP address
         */
        public String getIP() { return _ip; }

        /**
         * <p>Unique ID of the pinhole.
         *
         * @return 0-65535 or -1 if unset
         */
        public synchronized int getUID() { return _uid; }

        /**
         * <p>Unique ID of the pinhole.
         *
         * @param uid 0-65535
         */
        public synchronized void setUID(int uid) { _uid = uid; }

        /**
         * <p>Expiration time of the pinhole.
         *
         * @return absolute time or 0 if unset
         */
        public synchronized long getExpiration() { return _expires; }

        /**
         * <p>Expiration time of the pinhole.
         *
         * @param expires the expiry as an absolute time, or 0 for no expiry
         */
        public synchronized void setExpiration(long expires) { _expires = expires; }

        /**
         * <p>The hash code for this forward port.
         * @return the hash code
         */
        @Override
        public int hashCode() {
            return _ip.hashCode() ^ super.hashCode();
        }

        /**
         * <p>Ignores UID.
         */
        @Override
        public boolean equals(Object o) {
            if (o == this) return true;
            if (!(o instanceof IPv6ForwardPort)) return false;
            IPv6ForwardPort f = (IPv6ForwardPort) o;
            return _ip.equals(f.getIP()) && super.equals(o);
        }

        /**
         * <p>String representation of this forward port.
         */
        @Override
        public String toString() {
            return "IPv6FP " + name + ' ' + protocol + ' ' + _ip + ' ' + portNumber + ' ' + _uid + ' ' + _expires;
        }
    }

    /**
     * <p>Dumps out device info in semi-HTML format.
     *
     * @param args ignored; this diagnostic entry point takes no options
     * @throws Exception if the control point cannot be started or the search fails
     */
    public static void main(String[] args) throws Exception {
        Properties props = new Properties();
                props.setProperty(PROP_ADVANCED, "true");
        I2PAppContext ctx = new I2PAppContext(props);
        Set<String> addrs = UPnP.getLocalAddresses();
        List<InetAddress> ias = new ArrayList<>(addrs.size());
        for (String addr : addrs) {
                try {
                InetAddress ia = InetAddress.getByName(addr);
                ias.add(ia);
                } catch (UnknownHostException uhe) { /* ignored */ }
        }
        InetAddress[] binds = ias.toArray(new InetAddress[ias.size()]);
        UPnP cp = new UPnP(ctx, 8008, 8058, binds);
        org.cybergarage.upnp.UPnP.setEnable(org.cybergarage.upnp.UPnP.USE_ONLY_IPV4_ADDR);
        Debug.initialize(ctx);
        cp.setHTTPPort(49152 + ctx.random().nextInt(5000));
        cp.setSSDPPort(54152 + ctx.random().nextInt(5000));
        long start = System.currentTimeMillis();
        cp.start();
        long s2 = System.currentTimeMillis();
        System.err.println("Start took " + (s2 - start) + "ms"); // NOSONAR S106 CLI output
        System.err.println("Searching for UPnP devices"); // NOSONAR S106 CLI output
        start = System.currentTimeMillis();
        cp.search();
        s2 = System.currentTimeMillis();
        System.err.println("Search kickoff took " + (s2 - start) + "ms"); // NOSONAR S106 CLI output
        System.err.println("Waiting 10 seconds for responses"); // NOSONAR S106 CLI output
        Thread.sleep(10000);

            DeviceList list = cp.getDeviceList();
            if (list.isEmpty()) {
                System.err.println("No UPnP devices found"); // NOSONAR S106 CLI output
                System.exit(1);
            }
            System.err.println("Found " + list.size() + " devices."); // NOSONAR S106 CLI output
            System.err.println("Redirect the following output to an html file and view in a browser."); // NOSONAR S106 CLI output
            StringBuilder sb = new StringBuilder();
            Iterator<Device> it = list.iterator();
            int i = 0;
            while(it.hasNext()) {
                Device device = it.next();
                cp.listSubDev(device.toString(), device, sb);
                System.out.println("<h3>Device " + (++i) +
                                   ": " + DataHelper.escapeHTML(device.getFriendlyName()) + "</h3>"); // NOSONAR S106 CLI output
                System.out.println("<p>UDN: " + DataHelper.escapeHTML(device.getUDN())); // NOSONAR S106 CLI output
                System.out.println("<br>IP: " + getIP(device)); // NOSONAR S106 CLI output
                String loc = device.getLocation();
                if (loc != null && !loc.isEmpty())
                    System.out.println("<br>URL: <a href=\"" + loc + "\">" + loc + "</a>"); // NOSONAR S106 CLI output
                System.out.println(sb.toString()); // NOSONAR S106 CLI output
                sb.setLength(0);
            }

        System.exit(0);
    }

    /** <p>Bundle holding the translated console strings. */
    private static final String BUNDLE_NAME = "net.i2p.router.web.messages";

    /**
     * <p>Looks up a localised string in the console bundle.
     *
     * @param s the message key to look up
     * @return the translated string, or s itself when no translation exists
     */
    private final String _t(String s) {
        return Translate.getString(s, _context, BUNDLE_NAME);
    }

    /**
     * <p>Looks up a localised string and substitutes one argument.
     *
     * @param s the message key, containing a {0} placeholder
     * @param o the value substituted for {0}, not translated
     * @return the translated string with {0} replaced, or s itself when no
     *         translation exists
     */
    private final String _t(String s, Object o) {
        return Translate.getString(s, o, _context, BUNDLE_NAME);
    }

    /**
     * <p>Looks up a localised string and substitutes two arguments.
     *
     * @param s the message key, containing {0} and {1} placeholders
     * @param o the value substituted for {0}, not translated
     * @param o2 the value substituted for {1}, not translated
     * @return the translated string with the placeholders replaced, or s itself when
     *         no translation exists
     */
    private final String _t(String s, Object o, Object o2) {
        return Translate.getString(s, o, o2, _context, BUNDLE_NAME);
    }
}
