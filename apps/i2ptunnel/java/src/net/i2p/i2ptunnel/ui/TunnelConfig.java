package net.i2p.i2ptunnel.ui;

import java.io.File;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PClient;
import net.i2p.crypto.EncType;
import net.i2p.crypto.KeyGenerator;
import net.i2p.crypto.KeyPair;
import net.i2p.crypto.SigType;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.SimpleDataStructure;
import net.i2p.i2ptunnel.I2PTunnelClientBase;
import net.i2p.i2ptunnel.I2PTunnelConnectClient;
import net.i2p.i2ptunnel.I2PTunnelHTTPClient;
import net.i2p.i2ptunnel.I2PTunnelHTTPClientBase;
import net.i2p.i2ptunnel.I2PTunnelHTTPServer;
import net.i2p.i2ptunnel.I2PTunnelIRCClient;
import net.i2p.i2ptunnel.I2PTunnelServer;
import net.i2p.i2ptunnel.TunnelController;
import net.i2p.i2ptunnel.socks.I2PSOCKSTunnel;
import net.i2p.util.ConcurrentHashSet;
import net.i2p.util.PasswordManager;

/**
 * <p>Helper class to generate a valid TunnelController configuration from provided
 * settings.
 * <p>
 * This class is also used by Android.
 * Maintain as a stable API and take care not to break Android.
 *
 * @since 0.9.19 logic moved from IndexBean
 */
public class TunnelConfig {
    /** <p>Nickname for the shared client tunnel config. */
    public static final String SHARED_CLIENT_NICKNAME = "Shared Clients";

    /** <p>Prefix shared by the tunnel option keys. */
    private static final String OPT = TunnelController.PFX_OPTION;

    /** <p>App context, for the global context and key generation. */
    protected final I2PAppContext _context;

    /** <p>The tunnel type name. */
    private String _type;
    /** <p>The tunnel's display name. */
    private String _name;
    /** <p>The tunnel's description. */
    private String _description;
    /** <p>Host of the I2CP router. */
    private String _i2cpHost;
    /** <p>Port of the I2CP router. */
    private String _i2cpPort;
    /** <p>Inbound tunnel depth, -1 for the default. */
    private int _tunnelDepth = -1;
    /** <p>Inbound tunnel count, -1 for the default. */
    private int _tunnelQuantity = -1;
    /** <p>Inbound tunnel variance, -4 for the default. */
    private int _tunnelVariance = -4;
    /** <p>Backup inbound tunnels, -1 for the default. */
    private int _tunnelBackupQuantity = -1;
    /** <p>Outbound tunnel depth, -1 for the default. */
    private int _tunnelDepthOut = -1;
    /** <p>Outbound tunnel count, -1 for the default. */
    private int _tunnelQuantityOut = -1;
    /** <p>Outbound tunnel variance, -4 for the default. */
    private int _tunnelVarianceOut = -4;
    /** <p>Backup outbound tunnels, -1 for the default. */
    private int _tunnelBackupQuantityOut = -1;
    /** <p>Whether the tunnel starts with a delay. */
    private boolean _connectDelay;
    /** <p>Extra I2CP options typed by the user. */
    private String _customOptions;
    /** <p>Proxy list for the browsing proxy. */
    private String _proxyList;
    /** <p>Local port the tunnel listens on. */
    private int _port = -1;
    /** <p>Restriction on who may connect to the tunnel. */
    private String _reachableBy;
    /** <p>Destination of the peer tunnel, for client tunnels. */
    private String _targetDestination;
    /** <p>Host the client tunnel connects to. */
    private String _targetHost;
    /** <p>Port the client tunnel connects to. */
    private int _targetPort = -1;
    /** <p>Host name the server tunnel claims. */
    private String _spoofedHost;
    /** <p>File holding the tunnel's private keys. */
    private String _privKeyFile;
    /** <p>Advanced profile name for the tunnel. */
    private String _profile;
    /** <p>Whether the tunnel starts when the router boots. */
    private boolean _startOnLoad;
    /** <p>Whether the client tunnel is shared. */
    private boolean _sharedClient;
    /** <p>Minimum startup delay in seconds for server tunnels @since 0.9.68+. */
    private int _startupDelayMin;
    /** <p>Maximum startup delay in seconds for server tunnels @since 0.9.68+. */
    private int _startupDelayMax;
    /** <p>Minimum shutdown delay in seconds for server tunnels @since 0.9.68+. */
    private int _shutdownDelayMin;
    /** <p>Maximum shutdown delay in seconds for server tunnels @since 0.9.68+. */
    private int _shutdownDelayMax;
    /** <p>On/off options read from the config. */
    private final Set<String> _booleanOptions;
    /** <p>Valued options read from the config. */
    private final Map<String, String> _otherOptions;
    /** <p>User name for the proxy's basic auth. */
    private String _newProxyUser;
    /** <p>Password for the proxy's basic auth. */
    private String _newProxyPW;
    /** <p>The tunnel's destination, for server tunnels. */
    private Destination _dest;
    /** <p>Access filter definition for the tunnel. */
    private String _filterDefinition;
    /** <p>Encryption level requested for the tunnel. */
    private int _encryptMode;
    /** <p>Client authorization names, base64. */
    private String[] _clientNames;
    /** <p>Client authorization keys, base64. */
    private String[] _clientKeys;
    /** <p>Indices of the client entries to remove. */
    private Set<Integer> _clientRevocations;
    /** <p>Name for a newly added client entry. */
    private String _newClientName;
    /** <p>Key for a newly added client entry. */
    private String _newClientKey;
    /** <p>Whether a new client entry was submitted. */
    private boolean _addClientAuth;

    /**
     * <p>Creates an empty config, using the global context.
     */
    public TunnelConfig() {
        _context = I2PAppContext.getGlobalContext();
        _booleanOptions = new ConcurrentHashSet<>(4);
        _otherOptions = new ConcurrentHashMap<>(4);
    }

    /**
     * <p>What type of tunnel (httpclient, ircclient, client, or server).  This is
     * required when adding a new tunnel.
     *
     * @param type the internal tunnel type
     */
    public void setType(String type) {
        _type = (type != null ? type.trim() : null);
    }
    /**
     * <p>The type of tunnel.
     * @return the internal tunnel type, one of the values set by
     *         {@link #setType(String)}
     */
    public String getType() {
        return _type;
    }

    /** <p>Short name of the tunnel.
     * @param name name shown in the tunnel list
     */
    public void setName(String name) {
        _name = (name != null ? name.trim() : null);
    }
    /** <p>One line description.
     * @param description free text, '#' is replaced by a space
     */
    public void setDescription(String description) {
        // '#' will blow up DataHelper.storeProps()
        _description = (description != null ? description.replace('#', ' ').trim() : null);
    }
    /** <p>I2CP host the router is on, ignored when in router context.
     * @param host hostname of the I2CP router, ignored in router context
     */
    public void setClientHost(String host) {
        _i2cpHost = (host != null ? host.trim() : null);
    }
    /** <p>I2CP port the router is on, ignored when in router context.
     * @param port I2CP port, ignored in router context
     */
    public void setClientPort(String port) {
        _i2cpPort = (port != null ? port.trim() : null);
    }

    /** <p>How many hops to use for inbound tunnels
     * In or both in/out.
     * @param tunnelDepth hops per tunnel, negative for the default
     */
    public void setTunnelDepth(int tunnelDepth) {
        _tunnelDepth = tunnelDepth;
    }

    /** <p>How many parallel inbound tunnels to use
     * In or both in/out.
     * @param tunnelQuantity tunnels to maintain, negative for the default
     */
    public void setTunnelQuantity(int tunnelQuantity) {
        _tunnelQuantity = tunnelQuantity;
    }

    /** <p>How much randomisation to apply to the depth of tunnels
     * In or both in/out.
     * @param tunnelVariance depth spread, -2 or higher is meaningful
     */
    public void setTunnelVariance(int tunnelVariance) {
        _tunnelVariance = tunnelVariance;
    }

    /** <p>How many tunnels to hold in reserve to guard against failures
     * In or both in/out.
     * @param tunnelBackupQuantity spare tunnels, negative for the default
     */
    public void setTunnelBackupQuantity(int tunnelBackupQuantity) {
        _tunnelBackupQuantity = tunnelBackupQuantity;
    }

    /** <p>How many hops to use for outbound tunnels.
     * @param tunnelDepth hops per tunnel, negative copies the inbound depth
     * @since 0.9.33
     */
    public void setTunnelDepthOut(int tunnelDepth) {
        _tunnelDepthOut = tunnelDepth;
    }

    /** <p>How many parallel outbound tunnels to use.
     * @param tunnelQuantity tunnels to maintain, negative copies the inbound quantity
     * @since 0.9.33
     */
    public void setTunnelQuantityOut(int tunnelQuantity) {
        _tunnelQuantityOut = tunnelQuantity;
    }

    /** <p>How much randomisation to apply to the depth of outbound tunnels.
     * @param tunnelVariance depth spread, below -2 copies the inbound variance
     * @since 0.9.33
     */
    public void setTunnelVarianceOut(int tunnelVariance) {
        _tunnelVarianceOut = tunnelVariance;
    }

    /** <p>How many tunnels to hold in reserve to guard against failures.
     * @param tunnelBackupQuantity spare tunnels, negative copies the inbound count
     * @since 0.9.33
     */
    public void setTunnelBackupQuantityOut(int tunnelBackupQuantity) {
        _tunnelBackupQuantityOut = tunnelBackupQuantity;
    }

    /** <p>What I2P session overrides should be used.
     * @param customOptions space-separated key=value overrides, all tunnels
     */
    public void setCustomOptions(String customOptions) {
        _customOptions = (customOptions != null ? customOptions.trim() : null);
    }
    /** <p>What HTTP outproxies should be used (httpclient specific).
     * @param proxyList comma-separated outproxies, highest priority first
     */
    public void setProxyList(String proxyList) {
        _proxyList = (proxyList != null ? proxyList.trim() : null);
    }
    /** <p>What port should this client/httpclient/ircclient listen on.
     * @param port local listen port, negative to leave unset
     */
    public void setPort(int port) {
        _port = port;
    }
    /**
     * <p>What interface should this client/httpclient/ircclient listen on.
     * @param reachableBy interface address, or "" for all interfaces
     */
    public void setReachableBy(String reachableBy) {
        _reachableBy = (reachableBy != null ? reachableBy.trim() : null);
    }
    /** <p>What peer does this client tunnel point at.
     * @param dest Base64 or Base32 destination
     */
    public void setTargetDestination(String dest) {
        _targetDestination = (dest != null ? dest.trim() : null);
    }
    /** <p>What host does this server tunnel point at.
     * @param host target hostname, IPv4 or IPv6 address
     */
    public void setTargetHost(String host) {
        _targetHost = (host != null ? host.trim() : null);
    }
    /** <p>What port does this server tunnel point at.
     * @param port target port, negative to leave unset
     */
    public void setTargetPort(int port) {
        _targetPort = port;
    }
    /** <p>What host does this http server tunnel spoof.
     * @param host Host header sent to the web browser
     */
    public void setSpoofedHost(String host) {
        _spoofedHost = (host != null ? host.trim() : null);
    }
    /**
     * <p>Set the private key filename for this server tunnel.
     * Absolute paths and paths containing ".." are rejected to prevent
     * writes outside the config directory.
     *
     * @param file the private key filename, or null to clear
     */
    public void setPrivKeyFile(String file) {
        if (file != null) {
            file = file.trim();
            if (new File(file).isAbsolute() || file.contains("..")) {file = null;}
        }
        _privKeyFile = file;
    }
    /**
     * <p>The filename of the private key file.
     * @return the priv key file
     */
    public String getPrivKeyFile() {
        return _privKeyFile;
    }

    /**
     * <p>What filename is this server tunnel's alternate private keys stored in.
     * @param file key file path used only if the primary one is unusable
     * @since 0.9.30
     */
    public void setAltPrivKeyFile(String file) {
        if (file != null)
            _otherOptions.put(I2PTunnelServer.PROP_ALT_PKF, file.trim());
    }

    /**
     * <p>If called with any value, we want this tunnel to start whenever it is
     * loaded (aka right now and whenever the router is started up).
     * @param val true to start the tunnel on load
     */
    public void setStartOnLoad(boolean val) {
        _startOnLoad = val;
    }

    /**
     * <p>Share the private key with other client tunnels.
     * @param val true to share the private key with other client tunnels
     */
    public void setShared(boolean val) {
        _sharedClient = val;
    }

    /**
     * <p>The minimum startup delay in seconds for server tunnels.
     * @param val the minimum startup delay in seconds for server tunnels
     * @since 0.9.68+
     */
    public void setStartupDelayMin(int val) {
        _startupDelayMin = Math.max(0, val);
    }

    /**
     * <p>Returns the configured minimum startup delay.
     * @return the delay, in seconds
     * @since 0.9.68+
     */
    public int getStartupDelayMin() {
        return _startupDelayMin;
    }

    /**
     * <p>The maximum startup delay in seconds for server tunnels.
     * @param val the maximum startup delay in seconds for server tunnels
     * @since 0.9.68+
     */
    public void setStartupDelayMax(int val) {
        _startupDelayMax = Math.max(0, val);
    }

    /**
     * <p>Returns the configured maximum startup delay.
     * @return the delay, in seconds
     * @since 0.9.68+
     */
    public int getStartupDelayMax() {
        return _startupDelayMax;
    }

    /**
     * <p>The minimum shutdown delay in seconds for server tunnels.
     * @param val the minimum shutdown delay in seconds for server tunnels
     * @since 0.9.68+
     */
    public void setShutdownDelayMin(int val) {
        _shutdownDelayMin = Math.max(0, val);
    }

    /**
     * <p>Returns the configured minimum shutdown delay.
     * @return the delay, in seconds
     * @since 0.9.68+
     */
    public int getShutdownDelayMin() {
        return _shutdownDelayMin;
    }

    /**
     * <p>The maximum shutdown delay in seconds for server tunnels.
     * @param val the maximum shutdown delay in seconds for server tunnels
     * @since 0.9.68+
     */
    public void setShutdownDelayMax(int val) {
        _shutdownDelayMax = Math.max(0, val);
    }

    /**
     * <p>Returns the configured maximum shutdown delay.
     * @return the delay, in seconds
     * @since 0.9.68+
     */
    public int getShutdownDelayMax() {
        return _shutdownDelayMax;
    }

    /**
     * <p>Delay the connection to the target until the first client connects.
     * @param val true to delay the connection to the target until the first client connects
     */
    public void setConnectDelay(boolean val) {
        _connectDelay = val;
    }
    /** <p>Streaming profile, only "interactive" has an effect.
     * @param profile profile name, anything but "interactive" clears it
     */
    public void setProfile(String profile) {
        _profile = profile;
    }

    /** <p>Reduce the number of connections when idle.
     * @param val true to reduce while idle, false to leave the setting unset
     */
    public void setReduce(boolean val) {
        if (val)
            _booleanOptions.add("i2cp.reduceOnIdle");
        else
            _booleanOptions.remove("i2cp.reduceOnIdle");
    }
    /** <p>Close connections when idle.
     * @param val true to close while idle, false to leave the setting unset
     */
    public void setClose(boolean val) {
        if (val)
            _booleanOptions.add("i2cp.closeOnIdle");
        else
            _booleanOptions.remove("i2cp.closeOnIdle");
    }
    /** <p>Encrypt the lease set.
     * @param val true to encrypt, false to leave the setting unset
     */
    public void setEncrypt(boolean val) {
        if (val)
            _booleanOptions.add("i2cp.encryptLeaseSet");
        else
            _booleanOptions.remove("i2cp.encryptLeaseSet");
    }

    /**
     * <p>Set the lease set encryption mode.
     * @param mode 0 for none, 1 for LS1, 2 for blinded, 3-9 blinded with a secret or keys
     * @since 0.9.40
     */
    public void setEncryptMode(int mode) {
        setEncrypt(mode == 1);
        _encryptMode = mode;
    }

    /**
     * <p>Set the secret required to decrypt hidden encrypted LeaseSets.
     * @param s password shared with clients, blank to clear
     * @since 0.9.40
     */
    public void setBlindedPassword(String s) {
        if (s != null && !s.isEmpty())
            _otherOptions.put("i2cp.leaseSetSecret", Base64.encode(DataHelper.getUTF8(s.trim())));
        else
            _otherOptions.remove("i2cp.leaseSetSecret");
    }

    /**
     * <p>Multiple entries in form.
     * @param s display names, paired with the client keys
     * @since 0.9.41
     */
    public void addClientNames(String[] s) {
       _clientNames = s;
    }

    /**
     * <p>Multiple entries in form
     * Handles either order addClientName/addClientKey.
     * @param s Base64 32 byte keys, paired with the client names
     * @since 0.9.41
     */
    public void addClientKeys(String[] s) {
       _clientKeys = s;
    }

    /**
     * <p>Multiple entries in form.
     * @param s indexes of the client entries to revoke
     * @since 0.9.41
     */
    public void revokeClients(String[] s) {
        _clientRevocations = new HashSet<>(4);
        for (String k : s) {
            try {
                _clientRevocations.add(Integer.valueOf(Integer.parseInt(k)));
            } catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /**
     * <p>Handles either order newClientName/newClientKey.
     * @param s display name for the extra client, blank to auto-name it
     * @since 0.9.41
     */
    public void newClientName(String s) {
        _newClientName = s;
    }

    /**
     * <p>Handles either order newClientName/newClientKey.
     * @param s Base64 32 byte key for the extra client, blank to generate one
     * @since 0.9.41
     */
    public void newClientKey(String s) {
        _newClientKey = s;
    }

    /**
     * <p>Generate an extra per-client key, as for encrypt modes 6-9.
     * @param val true to add another client key
     * @since 0.9.41
     */
    public void setAddClient(boolean val) {
        _addClientAuth = val;
    }

    /** <p>Allow DCC in IRC clients.
     * @param val true to permit DCC, false to leave the setting unset
     */
    public void setDCC(boolean val) {
        if (val)
            _booleanOptions.add(I2PTunnelIRCClient.PROP_DCC);
        else
            _booleanOptions.remove(I2PTunnelIRCClient.PROP_DCC);
    }
    /** <p>Use SSL on the server port.
     * @param val true to terminate TLS, false to leave the setting unset
     */
    public void setUseSSL(boolean val) {
        if (val)
            _booleanOptions.add(I2PTunnelServer.PROP_USE_SSL);
        else
            _booleanOptions.remove(I2PTunnelServer.PROP_USE_SSL);
    }
    /** <p>Reject requests from inproxies.
     * @param val true to refuse forwarding headers, false to leave unset
     */
    public void setRejectInproxy(boolean val) {
        if (val)
            _booleanOptions.add(I2PTunnelHTTPServer.OPT_REJECT_INPROXY);
        else
            _booleanOptions.remove(I2PTunnelHTTPServer.OPT_REJECT_INPROXY);
    }

    /** <p>Reject requests carrying a Referer header.
     * @param val true to refuse Referer requests, false to leave unset
     * @since 0.9.25
     */
    public void setRejectReferer(boolean val) {
        if (val)
            _booleanOptions.add(I2PTunnelHTTPServer.OPT_REJECT_REFERER);
        else
            _booleanOptions.remove(I2PTunnelHTTPServer.OPT_REJECT_REFERER);
    }

    /** <p>Reject requests whose User-Agent matches the blocklist.
     * @param val true to apply the blocklist, false to leave unset
     * @since 0.9.25
     */
    public void setRejectUserAgents(boolean val) {
        if (val)
            _booleanOptions.add(I2PTunnelHTTPServer.OPT_REJECT_USER_AGENTS);
        else
            _booleanOptions.remove(I2PTunnelHTTPServer.OPT_REJECT_USER_AGENTS);
    }

    /** <p>Set the User-Agent blocklist.
     * @param val comma-separated substrings to refuse; "none" blocks a blank header
     * @since 0.9.25
     */
    public void setUserAgents(String val) {
        if (val != null)
            _otherOptions.put(I2PTunnelHTTPServer.OPT_USER_AGENTS, val.trim());
    }

    /** <p>Assign unique local hostnames for destination lookup.
     * @param val true to assign unique names, false to leave unset
     */
    public void setUniqueLocal(boolean val) {
        if (val)
            _booleanOptions.add(I2PTunnelServer.PROP_UNIQUE_LOCAL);
        else
            _booleanOptions.remove(I2PTunnelServer.PROP_UNIQUE_LOCAL);
    }

    /** <p>Enables the access list as a whitelist, servers only. */
    protected static final String PROP_ENABLE_ACCESS_LIST = "i2cp.enableAccessList";
    /** <p>Enables the access list as a blacklist, servers only. */
    protected static final String PROP_ENABLE_BLACKLIST = "i2cp.enableBlackList";

    /**
     * <p>Controls how other tunnels are checked for access.
     * <p>
     * The list used for whitelisting/blacklisting can be set with
     * {@link #setAccessList(String)}.
     *
     * @param mode 0 for no control, 1 for whitelist, 2 for blacklist
     */
    public void setAccessMode(int mode) {
        switch (mode) {
        case 1:
            _booleanOptions.add(PROP_ENABLE_ACCESS_LIST);
            _booleanOptions.remove(PROP_ENABLE_BLACKLIST);
            break;
        case 2:
            _booleanOptions.remove(PROP_ENABLE_ACCESS_LIST);
            _booleanOptions.add(PROP_ENABLE_BLACKLIST);
            break;
        default:
            _booleanOptions.remove(PROP_ENABLE_ACCESS_LIST);
            _booleanOptions.remove(PROP_ENABLE_BLACKLIST);
        }
    }

    /**
     * <p>Set the filter definition.
     * @param filterDefinition filter definition string, servers only
     * @since 0.9.40
     */
    public void setFilterDefinition(String filterDefinition) {
        if (filterDefinition != null) {
            filterDefinition = filterDefinition.trim();
            if (!filterDefinition.isEmpty())
                _filterDefinition = filterDefinition;
        }
    }

    /** <p>Delay opening to the target until the first client connects.
     * @param val true to delay the connect, false to leave the setting unset
     */
    public void setDelayOpen(boolean val) {
        if (val)
            _booleanOptions.add("i2cp.delayOpen");
        else
            _booleanOptions.remove("i2cp.delayOpen");
    }

    /**
     * <p>Controls how ephemeral the I2P Destination of a client tunnel is.
     * <p>
     * If {@link #setClose(boolean)} is set to false then mode 1 == mode 0.
     *
     * @param mode 0 for new dest on restart, 1 for new dest on resume from idle, 2 for persistent key
     */
    public void setNewDest(int mode) {
        switch (mode) {
        case 1:
            _booleanOptions.add("i2cp.newDestOnResume");
            _booleanOptions.remove("persistentClientKey");
            break;
        case 2:
            _booleanOptions.remove("i2cp.newDestOnResume");
            _booleanOptions.add("persistentClientKey");
            break;
        default:
            _booleanOptions.remove("i2cp.newDestOnResume");
            _booleanOptions.remove("persistentClientKey");
        }
    }

    /** <p>Idle time in minutes before reducing connections.
     * @param val minutes of idleness before reducing
     */
    public void setReduceTime(int val) {
        _otherOptions.put("i2cp.reduceIdleTime", minutesToMillis(val));
    }
    /** <p>Number of connections to reduce to when idle.
     * @param val connections left open while idle
     */
    public void setReduceCount(int val) {
        _otherOptions.put("i2cp.reduceQuantity", Integer.toString(val));
    }
    /** <p>Key for encrypting the lease set.
     * @param val Base64 lease set encryption key, servers only; blank removes it
     */
    public void setEncryptKey(String val) {
        if (val != null) {
            val = val.trim();
            if (val.isEmpty())
                _otherOptions.remove("i2cp.leaseSetKey");
            else
                _otherOptions.put("i2cp.leaseSetKey", val);
        }
    }

    /** <p>Comma-separated list of destinations to whitelist or blacklist.
     * @param val destinations, read as allow or deny per the access mode
     */
    public void setAccessList(String val) {
        if (val != null)
            _otherOptions.put("i2cp.accessList", val.trim().replace("\r\n", ",").replace("\n", ",").replace(" ", ","));
    }

    /** <p>Comma-separated list of HTTP outproxy jump servers.
     * @param val jump servers for multi-hop outproxying
     */
    public void setJumpList(String val) {
        if (val != null)
            _otherOptions.put(I2PTunnelHTTPClient.PROP_JUMP_SERVERS, val.trim().replace("\r\n", ",").replace("\n", ",").replace(" ", ","));
    }

    /** <p>Idle time in minutes before closing connections.
     * @param val minutes of idleness before closing
     */
    public void setCloseTime(int val) {
        _otherOptions.put("i2cp.closeIdleTime", minutesToMillis(val));
    }

    /**
     * <p>Convert a minutes setting to the milliseconds the I2CP option needs,
     * saturating instead of overflowing — 35853 minutes already wraps int to
     * a negative idle time that the router then treats as "close immediately".
     *
     * @param minutes the configured minutes, negative values pass through scaled
     * @return the value as a decimal milliseconds string
     * @since 0.9.72+
     */
    static String minutesToMillis(int minutes) {
        long ms = (long) minutes * 60 * 1000;
        if (ms > Integer.MAX_VALUE) {
            ms = Integer.MAX_VALUE;
        } else if (ms < Integer.MIN_VALUE) {
            ms = Integer.MIN_VALUE;
        }
        return Integer.toString((int) ms);
    }

    /** <p>Allow the User-Agent header to pass through the HTTP client.
     * @param val true to forward the header, false to leave the setting unset
     */
    public void setAllowUserAgent(boolean val) {
        if (val)
            _booleanOptions.add(I2PTunnelHTTPClient.PROP_USER_AGENT);
        else
            _booleanOptions.remove(I2PTunnelHTTPClient.PROP_USER_AGENT);
    }
    /** <p>Allow the Referer header to pass through the HTTP client.
     * @param val true to forward the header, false to leave the setting unset
     */
    public void setAllowReferer(boolean val) {
        if (val)
            _booleanOptions.add(I2PTunnelHTTPClient.PROP_REFERER);
        else
            _booleanOptions.remove(I2PTunnelHTTPClient.PROP_REFERER);
    }
    /** <p>Allow the Accept header to pass through the HTTP client.
     * @param val true to forward the header, false to leave the setting unset
     */
    public void setAllowAccept(boolean val) {
        if (val)
            _booleanOptions.add(I2PTunnelHTTPClient.PROP_ACCEPT);
        else
            _booleanOptions.remove(I2PTunnelHTTPClient.PROP_ACCEPT);
    }
    /**
     * <p>Refuse a sub-resource that a page on the other network asked the browser to
     * load. Unlike the header options above, this one defaults to true, so leaving it
     * out of the option set turns the block off rather than restoring a default -
     * the option is written out as true or false either way.
     *
     * @param val true to block cross-network sub-resources, false to allow them
     * @since 0.9.72+
     */
    public void setBlockCrossNetwork(boolean val) {
        if (val)
            _booleanOptions.add(I2PTunnelHTTPClient.PROP_BLOCK_CROSS_NETWORK);
        else
            _booleanOptions.remove(I2PTunnelHTTPClient.PROP_BLOCK_CROSS_NETWORK);
    }
    /** <p>Allow SSL connections through the HTTP client.
     * @param val true to forward SSL requests, false to leave the setting unset
     */
    public void setAllowInternalSSL(boolean val) {
        if (val)
            _booleanOptions.add(I2PTunnelHTTPClient.PROP_INTERNAL_SSL);
        else
            _booleanOptions.remove(I2PTunnelHTTPClient.PROP_INTERNAL_SSL);
    }

    /** <p>Bundle reply info for multihoming.
     * @param val true to bundle reply info, false to leave the setting unset
     */
    public void setMultihome(boolean val) {
        if (val)
            _booleanOptions.add("shouldBundleReplyInfo");
        else
            _booleanOptions.remove("shouldBundleReplyInfo");
    }

    /**
     * <p>Sets whether authentication should be used for client proxy tunnels.
     * Supported authentication types: "basic", "digest".
     *
     * @param authType the authentication type, or "false" for no authentication
     */
    public void setProxyAuth(String authType) {
        if (authType != null)
            _otherOptions.put(I2PTunnelHTTPClientBase.PROP_AUTH, authType.trim());
    }

    /** <p>Username for client proxy authentication.
     * @param s username presented to the outproxy
     */
    public void setProxyUsername(String s) {
        if (s != null)
            _newProxyUser = s.trim();
    }

    /** <p>Password for client proxy authentication.
     * @param s password presented to the outproxy
     */
    public void setProxyPassword(String s) {
        if (s != null)
            _newProxyPW = s.trim();
    }

    /**
     * <p>Sets whether authentication is required for any of the configured
     * outproxies.
     *
     * @param val true if authentication is required, false otherwise
     */
    public void setOutproxyAuth(boolean val) {
        if (val)
            _booleanOptions.add(I2PTunnelHTTPClientBase.PROP_OUTPROXY_AUTH);
        else
            _booleanOptions.remove(I2PTunnelHTTPClientBase.PROP_OUTPROXY_AUTH);
    }

    /** <p>Username for outproxy authentication.
     * @param s username presented to each outproxy
     */
    public void setOutproxyUsername(String s) {
        if (s != null)
            _otherOptions.put(I2PTunnelHTTPClientBase.PROP_OUTPROXY_USER, s.trim());
    }

    /** <p>Password for outproxy authentication.
     * @param s password presented to each outproxy
     */
    public void setOutproxyPassword(String s) {
        if (s != null)
            _otherOptions.put(I2PTunnelHTTPClientBase.PROP_OUTPROXY_PW, s.trim());
    }

    /** <p>Comma-separated list of SSL-capable outproxies.
     * @param s outproxies reachable over SSL, for 3-hop tunnels
     */
    public void setSslProxies(String s) {
        if (s != null)
            _otherOptions.put(I2PTunnelHTTPClient.PROP_SSL_OUTPROXIES, s.trim().replace(" ", ","));
    }

    /** <p>Use the outproxy plugin for HTTP requests.
     * @param val true to use the plugin, false to leave the setting unset
     */
    public void setUseOutproxyPlugin(boolean val) {
        if (val)
            _booleanOptions.add(I2PTunnelHTTPClientBase.PROP_USE_OUTPROXY_PLUGIN);
        else
            _booleanOptions.remove(I2PTunnelHTTPClientBase.PROP_USE_OUTPROXY_PLUGIN);
    }

    /**
     * <p>Set the type of the outproxy.
     * @param s "connect" or "socks"
     * @since 0.9.57
     */
    public void setOutproxyType(String s) {
        if (s != null)
            _otherOptions.put(I2PSOCKSTunnel.PROP_OUTPROXY_TYPE, s.trim());
    }

    /** <p>Streaming connection limit properties, moved from IndexBean. */
    public static final String PROP_MAX_CONNS_MIN = TunnelController.PROP_MAX_CONNS_MIN;
    /** <p>Hourly connection limit. */
    public static final String PROP_MAX_CONNS_HOUR = TunnelController.PROP_MAX_CONNS_HOUR;
    /** <p>Daily connection limit. */
    public static final String PROP_MAX_CONNS_DAY = TunnelController.PROP_MAX_CONNS_DAY;
    /** <p>Minute total connection limit, across all peers. */
    public static final String PROP_MAX_TOTAL_CONNS_MIN = TunnelController.PROP_MAX_TOTAL_CONNS_MIN;
    /** <p>Hourly total connection limit, across all peers. */
    public static final String PROP_MAX_TOTAL_CONNS_HOUR = TunnelController.PROP_MAX_TOTAL_CONNS_HOUR;
    /** <p>Daily total connection limit, across all peers. */
    public static final String PROP_MAX_TOTAL_CONNS_DAY = TunnelController.PROP_MAX_TOTAL_CONNS_DAY;
    /** <p>Concurrent stream limit. */
    public static final String PROP_MAX_STREAMS = TunnelController.PROP_MAX_STREAMS;

    /** <p>Max connections per minute.
     * @param val connections allowed per minute, 0 for unlimited
     */
    public void setLimitMinute(int val) {
        _otherOptions.put(PROP_MAX_CONNS_MIN, Integer.toString(val));
    }

    /** <p>Max connections per hour.
     * @param val connections allowed per hour, 0 for unlimited
     */
    public void setLimitHour(int val) {
        _otherOptions.put(PROP_MAX_CONNS_HOUR, Integer.toString(val));
    }

    /** <p>Max connections per day.
     * @param val connections allowed per day, 0 for unlimited
     */
    public void setLimitDay(int val) {
        _otherOptions.put(PROP_MAX_CONNS_DAY, Integer.toString(val));
    }

    /** <p>Max total connections per minute.
     * @param val connections allowed for all peers per minute, 0 for unlimited
     */
    public void setTotalMinute(int val) {
        _otherOptions.put(PROP_MAX_TOTAL_CONNS_MIN, Integer.toString(val));
    }

    /** <p>Max total connections per hour.
     * @param val connections allowed for all peers per hour, 0 for unlimited
     */
    public void setTotalHour(int val) {
        _otherOptions.put(PROP_MAX_TOTAL_CONNS_HOUR, Integer.toString(val));
    }

    /** <p>Max total connections per day.
     * @param val connections allowed for all peers per day, 0 for unlimited
     */
    public void setTotalDay(int val) {
        _otherOptions.put(PROP_MAX_TOTAL_CONNS_DAY, Integer.toString(val));
    }

    /** <p>Max concurrent streams.
     * @param val streams allowed concurrently, 0 for unlimited
     */
    public void setMaxStreams(int val) {
        _otherOptions.put(PROP_MAX_STREAMS, Integer.toString(val));
    }

    /**
     * <p>POST limits.
     * @param val POST or PUT requests allowed per peer per check window
     */
    public void setPostMax(int val) {
        _otherOptions.put(I2PTunnelHTTPServer.OPT_POST_MAX, Integer.toString(val));
    }

    /** <p>Max total POST requests in the check window.
     * @param val requests allowed for all peers, 0 for unlimited
     */
    public void setPostTotalMax(int val) {
        _otherOptions.put(I2PTunnelHTTPServer.OPT_POST_TOTAL_MAX, Integer.toString(val));
    }

    /** <p>POST check window in minutes.
     * @param val minutes per window, converted to seconds on the way out
     */
    public void setPostCheckTime(int val) {
        _otherOptions.put(I2PTunnelHTTPServer.OPT_POST_WINDOW, Integer.toString(val * 60));
    }

    /** <p>POST ban duration in minutes.
     * @param val minutes to ban a peer for a per-peer overrun
     */
    public void setPostBanTime(int val) {
        _otherOptions.put(I2PTunnelHTTPServer.OPT_POST_BAN_TIME, Integer.toString(val * 60));
    }

    /** <p>Total POST ban duration in minutes.
     * @param val minutes to ban everyone for a window overrun
     */
    public void setPostTotalBanTime(int val) {
        _otherOptions.put(I2PTunnelHTTPServer.OPT_POST_TOTAL_BAN_TIME, Integer.toString(val * 60));
    }

    /** <p>Signature type for the destination.
     * @param val SigType code, or the default if null
     */
    public void setSigType(String val) {
        if (val != null)
            _otherOptions.put(I2PClient.PROP_SIGTYPE, val.trim());
    }

    /**
     * <p>Adds to existing, comma separated.
     * @param val encryption type to append to the lease set encryption list
     * @since 0.9.44
     */
    public void setEncType(String val) {
        if (val != null) {
            String p = _otherOptions.get("i2cp.leaseSetEncType");
            if (p != null)
                val = p + ',' + val;
            _otherOptions.put("i2cp.leaseSetEncType", val);
        }
    }

    /** <p>Random key for inbound tunnels.
     * @param s Base64 persistent key, servers and persistent clients; blank removes it
     */
    public void setInboundRandomKey(String s) {
        if (s != null) {
            s = s.trim();
            if (s.isEmpty())
                _otherOptions.remove("inbound.randomKey");
            else
                _otherOptions.put("inbound.randomKey", s);
        }
    }

    /** <p>Random key for outbound tunnels.
     * @param s Base64 persistent key, servers and persistent clients; blank removes it
     */
    public void setOutboundRandomKey(String s) {
        if (s != null) {
            s = s.trim();
            if (s.isEmpty())
                _otherOptions.remove("outbound.randomKey");
            else
                _otherOptions.put("outbound.randomKey", s);
        }
    }

    /** <p>Private key used to sign the lease set.
     * @param s SigType prefixed Base64 signing key, LS1 only
     */
    public void setLeaseSetSigningPrivateKey(String s) {
        if (s != null)
            _otherOptions.put("i2cp.leaseSetSigningPrivateKey", s.trim());
    }

    /** <p>Private key used to encrypt the lease set.
     * @param s EncType prefixed Base64 encryption key, servers only
     */
    public void setLeaseSetPrivateKey(String s) {
        if (s != null)
            _otherOptions.put("i2cp.leaseSetPrivateKey", s.trim());
    }

    /**
     * <p>This is easier than requiring TunnelConfig to talk to
     * TunnelControllerGroup and TunnelController.
     *
     * @param dest the current Destination for this tunnel.
     */
    public void setDestination(Destination dest) {
        _dest = dest;
    }

    /**
     * <p>Based on all provided data, create a set of configuration parameters
     * suitable for use in a TunnelController.  This will replace (not add to)
     * any existing parameters, so this should return a comprehensive mapping.
     *
     * @return a new {@link Properties} holding the settings for a
     *         TunnelController, replacing rather than merging any existing ones
     */
    public Properties getConfig() {
        Properties config = new Properties();
        updateConfigGeneric(config);
        setClientServerConfig(config);

        // override bundle setting set above
        if (!TunnelController.isClient(_type) &&
            !TunnelController.TYPE_HTTP_SERVER.equals(_type) &&
            !TunnelController.TYPE_STREAMR_SERVER.equals(_type)) {
            config.setProperty(TunnelController.OPT_BUNDLE_REPLY, "true");
        }

        setProxyOptions(config);
        setDestinationConfig(config);
        setPersistentKeysConfig(config);

        return config;
    }

    /**
     * <p>Set the interface or target host and the generic client or
     * server options, including the encryption mode for servers.
     *
     * @param config the config to fill
     */
    private void setClientServerConfig(Properties config) {
        if ((TunnelController.isClient(_type) && !TunnelController.TYPE_STREAMR_CLIENT.equals(_type)) ||
            TunnelController.TYPE_STREAMR_SERVER.equals(_type)) {
            // streamrserver uses interface
            if (_reachableBy != null)
                config.setProperty(TunnelController.PROP_INTFC, _reachableBy);
            else
                config.setProperty(TunnelController.PROP_INTFC, "");
        } else {
            // streamrclient uses targetHost
            if (_targetHost != null)
                config.setProperty(TunnelController.PROP_TARGET_HOST, _targetHost);
        }

        if (TunnelController.isClient(_type)) {
            // generic client stuff
            if (_port >= 0)
                config.setProperty(TunnelController.PROP_LISTEN_PORT, Integer.toString(_port));
            config.setProperty(TunnelController.PROP_SHARED, _sharedClient + "");
            // see I2PTunnelHTTPClient
            if (TunnelController.TYPE_HTTP_CLIENT.equals(_type))
                _booleanOptions.add(I2PTunnelHTTPClient.PROP_SSL_SET);
            for (String p : _booleanClientOpts)
                config.setProperty(OPT + p, Boolean.toString(_booleanOptions.contains(p)));
            for (String p : _otherClientOpts) {
                if (_otherOptions.containsKey(p))
                    config.setProperty(OPT + p, _otherOptions.get(p));
            }
        } else {
            // generic server stuff
            if (_targetPort >= 0)
                config.setProperty(TunnelController.PROP_TARGET_PORT, Integer.toString(_targetPort));

            if (_filterDefinition != null)
                config.setProperty(TunnelController.PROP_FILTER, _filterDefinition);

            // see TunnelController.setConfig()
            _booleanOptions.add(TunnelController.PROP_LIMITS_SET);
            for (String p : _booleanServerOpts) {
                config.setProperty(OPT + p, Boolean.toString(_booleanOptions.contains(p)));
            }

            for (String p : _otherServerOpts) {
                if (_otherOptions.containsKey(p))
                    config.setProperty(OPT + p, _otherOptions.get(p));
            }
            processEncryptMode(config);
        }
    }

    /**
     * <p>Set the outproxy list and migrate or add proxy authentication
     * digests for HTTP, CONNECT, and SOCKS tunnels.
     *
     * @param config the config to fill
     */
    private void setProxyOptions(Properties config) {
        // generic proxy stuff
        if (TunnelController.TYPE_HTTP_CLIENT.equals(_type) || TunnelController.TYPE_CONNECT.equals(_type) ||
            TunnelController.TYPE_SOCKS.equals(_type) ||TunnelController.TYPE_SOCKS_IRC.equals(_type)) {
            for (String p : _booleanProxyOpts)
                config.setProperty(OPT + p, Boolean.toString(_booleanOptions.contains(p)));
            if (_proxyList != null)
                config.setProperty(TunnelController.PROP_PROXIES, _proxyList);
        }

        // Proxy auth including migration to MD5 and SHA256
        if (TunnelController.TYPE_HTTP_CLIENT.equals(_type) || TunnelController.TYPE_CONNECT.equals(_type)) {
            // Migrate even if auth is disabled
            // go get the old from custom options that updateConfigGeneric() put in there
            String puser = OPT + I2PTunnelHTTPClientBase.PROP_USER;
            String user = config.getProperty(puser);
            String ppw = OPT + I2PTunnelHTTPClientBase.PROP_PW;
            String pw = config.getProperty(ppw);
            if (user != null && pw != null && !user.isEmpty() && !pw.isEmpty()) {
                String pmd5 = OPT + I2PTunnelHTTPClientBase.PROP_PROXY_DIGEST_PREFIX +
                              user + I2PTunnelHTTPClientBase.PROP_PROXY_DIGEST_SUFFIX;
                if (config.getProperty(pmd5) == null) {
                    // not in there, migrate
                    String realm = _type.equals(TunnelController.TYPE_HTTP_CLIENT) ? I2PTunnelHTTPClient.AUTH_REALM
                                                              : I2PTunnelConnectClient.AUTH_REALM;
                    String hex = PasswordManager.md5Hex(realm, user, pw);
                    if (hex != null) {
                        config.setProperty(pmd5, hex);
                        config.remove(puser);
                        config.remove(ppw);
                    }
                }
                // SHA256 RFC 7616
                String psha256 = OPT + I2PTunnelHTTPClientBase.PROP_PROXY_DIGEST_PREFIX +
                                 user + I2PTunnelHTTPClientBase.PROP_PROXY_DIGEST_SHA256_SUFFIX;
                if (config.getProperty(psha256) == null) {
                    // not in there, add it
                    String realm = _type.equals(TunnelController.TYPE_HTTP_CLIENT) ? I2PTunnelHTTPClient.AUTH_REALM
                                                              : I2PTunnelConnectClient.AUTH_REALM;
                    String hex = PasswordManager.sha256Hex(realm, user, pw);
                    if (hex != null)
                        config.setProperty(psha256, hex);
                }
            }
            // New user/password
            String auth = _otherOptions.get(I2PTunnelHTTPClientBase.PROP_AUTH);
            if (auth != null && !auth.equals("false")) {
                if (_newProxyUser != null && _newProxyPW != null &&
                    !_newProxyUser.isEmpty() && !_newProxyPW.isEmpty()) {
                    String pmd5 = OPT + I2PTunnelHTTPClientBase.PROP_PROXY_DIGEST_PREFIX +
                                  _newProxyUser + I2PTunnelHTTPClientBase.PROP_PROXY_DIGEST_SUFFIX;
                    String realm = _type.equals(TunnelController.TYPE_HTTP_CLIENT) ? I2PTunnelHTTPClient.AUTH_REALM
                                                              : I2PTunnelConnectClient.AUTH_REALM;
                    String hex = PasswordManager.md5Hex(realm, _newProxyUser, _newProxyPW);
                    if (hex != null)
                        config.setProperty(pmd5, hex);
                    String psha256 = OPT + I2PTunnelHTTPClientBase.PROP_PROXY_DIGEST_PREFIX +
                                     _newProxyUser + I2PTunnelHTTPClientBase.PROP_PROXY_DIGEST_SHA256_SUFFIX;
                    hex = PasswordManager.sha256Hex(realm, _newProxyUser, _newProxyPW);
                    if (hex != null)
                        config.setProperty(psha256, hex);
                }
            }
        } else if (TunnelController.TYPE_SOCKS.equals(_type) || TunnelController.TYPE_SOCKS_IRC.equals(_type)) {
            // As of 0.9.57, was in UI but unimplemented before,
            // so use SHA256
            String auth = _otherOptions.get(I2PTunnelHTTPClientBase.PROP_AUTH);
            if (auth != null && !auth.equals("false")) {
                if (_newProxyUser != null && _newProxyPW != null &&
                    !_newProxyUser.isEmpty() && !_newProxyPW.isEmpty()) {
                    String psha256 = OPT + I2PTunnelHTTPClientBase.PROP_PROXY_DIGEST_PREFIX +
                                     _newProxyUser + I2PTunnelHTTPClientBase.PROP_PROXY_DIGEST_SHA256_SUFFIX;
                    String hex = PasswordManager.sha256Hex(I2PSOCKSTunnel.AUTH_REALM, _newProxyUser, _newProxyPW);
                    if (hex != null)
                        config.setProperty(psha256, hex);
                }
            }
        }
    }

    /**
     * <p>Set the destination, spoofed host, bidirectional server
     * interface, and IRC DCC options.
     *
     * @param config the config to fill
     */
    private void setDestinationConfig(Properties config) {
        if (TunnelController.TYPE_IRC_CLIENT.equals(_type) ||
            TunnelController.TYPE_STD_CLIENT.equals(_type) ||
            TunnelController.TYPE_STREAMR_CLIENT.equals(_type)) {
            if (_targetDestination != null)
                config.setProperty(TunnelController.PROP_DEST, _targetDestination);
        } else if (TunnelController.TYPE_HTTP_SERVER.equals(_type) ||
                   TunnelController.TYPE_HTTP_BIDIR_SERVER.equals(_type)) {
            if (_spoofedHost != null)
                config.setProperty(TunnelController.PROP_SPOOFED_HOST, _spoofedHost);
            for (String p : _httpServerOpts)
                if (_otherOptions.containsKey(p))
                    config.setProperty(OPT + p, _otherOptions.get(p));
        }
        if (TunnelController.TYPE_HTTP_BIDIR_SERVER.equals(_type)) {
            if (_port >= 0)
                config.setProperty(TunnelController.PROP_LISTEN_PORT, Integer.toString(_port));
            if (_reachableBy != null)
                config.setProperty(TunnelController.PROP_INTFC, _reachableBy);
            else if (_targetHost != null)
                config.setProperty(TunnelController.PROP_INTFC, _targetHost);
            else
                config.setProperty(TunnelController.PROP_INTFC, "");
        }

        if (TunnelController.TYPE_IRC_CLIENT.equals(_type)) {
            boolean dcc = _booleanOptions.contains(I2PTunnelIRCClient.PROP_DCC);
            config.setProperty(OPT + I2PTunnelIRCClient.PROP_DCC,
                               Boolean.toString(dcc));
            // add some sane server options since they aren't in the GUI (yet)
            if (dcc) {
                config.setProperty(OPT + PROP_MAX_CONNS_MIN, "3");
                config.setProperty(OPT + PROP_MAX_CONNS_HOUR, "10");
                config.setProperty(OPT + PROP_MAX_TOTAL_CONNS_MIN, "5");
                config.setProperty(OPT + PROP_MAX_TOTAL_CONNS_HOUR, "25");
            }
        }
    }

    /**
     * <p>Add persistent random keys and lease set signing and encryption
     * keys for non-client tunnels and clients with persistent keys.
     *
     * @param config the config to fill
     */
    private void setPersistentKeysConfig(Properties config) {
        if (!TunnelController.isClient(_type) || _booleanOptions.contains("persistentClientKey")) {
            // As of 0.9.17, add a persistent random key if not present
            String p = OPT + "inbound.randomKey";
            if (!config.containsKey(p)) {
                byte[] rk = new byte[32];
                _context.random().nextBytes(rk);
                config.setProperty(p, Base64.encode(rk));
                p = OPT + "outbound.randomKey";
                _context.random().nextBytes(rk);
                config.setProperty(p, Base64.encode(rk));
            }

            // As of 0.9.18, add persistent leaseset keys if not present
            // but only if we know the sigtype
            // Server enctype migration here
            String dflt;
            if (TunnelController.TYPE_STD_SERVER.equals(_type) ||
                TunnelController.TYPE_HTTP_SERVER.equals(_type) ||
                TunnelController.TYPE_IRC_SERVER.equals(_type) ||
                TunnelController.TYPE_STREAMR_SERVER.equals(_type)) {
                dflt = "4";
            } else {
                dflt = "4,0";
            }
            String senc = config.getProperty(OPT + "i2cp.leaseSetEncType", dflt);
            String slstyp = config.getProperty(OPT + "i2cp.leaseSetType", "0");
            if (senc.equals("0") && slstyp.equals("0")) {
                // only for LS1
                p = OPT + "i2cp.leaseSetSigningPrivateKey";
                if (!config.containsKey(p)) {
                    SigType type;
                    if (_dest != null) {
                        type = _dest.getSigType();
                    } else {
                        String ssigtyp = config.getProperty(OPT + "i2cp.destination.sigType", "0");
                        type = SigType.parseSigType(ssigtyp);
                    }
                    if (type != null) {
                        try {
                            SimpleDataStructure[] keys = KeyGenerator.getInstance().generateSigningKeys(type);
                            config.setProperty(p, type.name() + ':' + keys[1].toBase64());
                        } catch (GeneralSecurityException gse) {
                            // so much for that
                        }
                    }
                }
            }

            // persistent LS encryption keys
            // multiple types as of 0.9.46, add missing ones
            p = OPT + "i2cp.leaseSetPrivateKey";
            String skeys = config.getProperty(p);
            // normalize it first to make the code below easier
            if (skeys != null && !skeys.isEmpty() && !skeys.contains(":"))
                config.setProperty(p, "ELGAMAL_2048:" + skeys);
            String[] senca = DataHelper.split(senc, ",");
            // for each configured enc type, generate a key if we don't have it
            for (int i = 0; i < senca.length; i++) {
                EncType type = EncType.parseEncType(senca[i]);
                if (type != null && type.isAvailable()) {
                    String stype = type.toString();
                    skeys = config.getProperty(p, "");
                    if (!skeys.contains(stype + ':')) {
                        KeyPair keys = KeyGenerator.getInstance().generatePKIKeys(type);
                        if (!skeys.isEmpty())
                            config.setProperty(p, skeys + ',' + stype + ':' + keys.getPrivate().toBase64());
                        else
                            config.setProperty(p, stype + ':' + keys.getPrivate().toBase64());
                    }
                }
            }
        }
    }

    /**
     * <p>Servers only.
     *
     * @param config the tunnel config properties whose lease set options are
     *               set or cleared to match the selected encryption mode
     * @since 0.9.41 pulled out from {@link #getConfig()} above
     */
    private void processEncryptMode(Properties config) {
        switch (_encryptMode) {
          case 0:  // none
          default:
            config.remove(OPT + "i2cp.leaseSetSecret");
            config.remove(OPT + "i2cp.leaseSetType");
            config.remove(OPT + "i2cp.leaseSetKey");
            config.remove(OPT + "i2cp.leaseSetPrivKey");
            break;

          case 10:  // none (LS2)
            config.put(OPT + "i2cp.leaseSetType", "3");
            config.remove(OPT + "i2cp.leaseSetSecret");
            config.remove(OPT + "i2cp.leaseSetAuthType");
            config.remove(OPT + "i2cp.leaseSetKey");
            config.remove(OPT + "i2cp.leaseSetPrivKey");
            break;

          case 1:  // encrypted LS1
            addLeaseSetPrivKey(config, false);
            config.remove(OPT + "i2cp.leaseSetSecret");
            config.remove(OPT + "i2cp.leaseSetAuthType");
            break;

          case 2:  // blinded
            config.put(OPT + "i2cp.leaseSetType", "5");
            config.remove(OPT + "i2cp.leaseSetSecret");
            config.remove(OPT + "i2cp.leaseSetAuthType");
            config.remove(OPT + "i2cp.leaseSetKey");
            config.remove(OPT + "i2cp.leaseSetPrivKey");
            break;

          case 3:  // blinded + secret
            config.put(OPT + "i2cp.leaseSetType", "5");
            config.remove(OPT + "i2cp.leaseSetAuthType");
            config.remove(OPT + "i2cp.leaseSetKey");
            config.remove(OPT + "i2cp.leaseSetPrivKey");
            break;

          case 4:  // blinded, shared key (implicit PSK)
            addLeaseSetPrivKey(config, true);
            config.remove(OPT + "i2cp.leaseSetSecret");
            config.put(OPT + "i2cp.leaseSetAuthType", "2");
            break;

          case 5:  // blinded, secret, shared key (implicit PSK)
            addLeaseSetPrivKey(config, true);
            config.put(OPT + "i2cp.leaseSetAuthType", "2");
            break;

          case 6:  // blinded, per-client PSK
            addLeaseSetPrivKey(config, true);
            config.remove(OPT + "i2cp.leaseSetSecret");
            config.put(OPT + "i2cp.leaseSetAuthType", "2");
            break;

          case 7:  // blinded, secret, per-client PSK
            addLeaseSetPrivKey(config, true);
            config.put(OPT + "i2cp.leaseSetAuthType", "2");
            break;

          case 8:  // blinded, per-client DH
            addLeaseSetPrivKey(config, true);
            config.remove(OPT + "i2cp.leaseSetSecret");
            config.put(OPT + "i2cp.leaseSetAuthType", "1");
            break;

          case 9:  // blinded, secret, per-client DH
            addLeaseSetPrivKey(config, true);
            config.put(OPT + "i2cp.leaseSetAuthType", "1");
            break;

        }

        setPerClientKeys(config);
    }

    /**
     * <p>Add the per-client PSK or DH keys for encrypt modes 6-9,
     * generating new keys as needed.
     *
     * @param config the config to fill
     */
    private void setPerClientKeys(Properties config) {
        // per-client keys
        String pfx;
        if (_encryptMode == 6 || _encryptMode == 7) {
            pfx = OPT + "i2cp.leaseSetClient.psk.";
        } else if (_encryptMode == 8 || _encryptMode == 9) {
            pfx = OPT + "i2cp.leaseSetClient.dh.";
        } else {
            pfx = null;
        }
        List<String> clientAuth = null;
        if (pfx != null) {
            if (_clientNames != null && _clientKeys != null && _clientNames.length == _clientKeys.length) {
                clientAuth = new ArrayList<>(4);
            } else if (_addClientAuth || _encryptMode == 6 || _encryptMode == 7) {
                // force one client for per-client PSK
                clientAuth = new ArrayList<>(1);
                if (!_addClientAuth) {
                    _addClientAuth = true;
                    if (_newClientName == null || _newClientName.isEmpty())
                        _newClientName = GeneralHelper._t("Client", _context) + " 1";
                }
            }
        }
        if (pfx != null && clientAuth != null) {
            if (_clientNames != null && _clientKeys != null && _clientNames.length == _clientKeys.length) {
                for (int i = 0; i < _clientNames.length; i++) {
                    if (_clientRevocations != null && _clientRevocations.contains(Integer.valueOf(i)))
                       continue;
                    String name = _clientNames[i];
                    String key = _clientKeys[i];
                    byte[] b = Base64.decode(key);
                    if (b == null || b.length != 32)
                       continue;
                    if (!name.isEmpty())
                        name = Base64.encode(DataHelper.getUTF8(name));
                    else
                        name = Base64.encode(DataHelper.getUTF8(GeneralHelper._t("Client", _context) + ' ' + (i + 1)));
                    clientAuth.add(name + ':' + key);
                }
                if (clientAuth.isEmpty() && !_addClientAuth) {
                    // if we revoked all of them, add a new one
                    _addClientAuth = true;
                    _newClientName = GeneralHelper._t("Client", _context) + " 1";
                }
            }
            if (_addClientAuth && _newClientName != null) {
                String name = _newClientName;
                if (!name.isEmpty())
                    name = Base64.encode(DataHelper.getUTF8(name));
                else
                    name = Base64.encode(DataHelper.getUTF8(GeneralHelper._t("Client", _context) + ' ' + (clientAuth.size() + 1)));
                String key;
                if (_encryptMode == 6 || _encryptMode == 7) {
                    byte[] b = new byte[32];
                    _context.random().nextBytes(b);
                    key = Base64.encode(b);
                    clientAuth.add(name + ':' + key);
                } else if (_encryptMode == 8 || _encryptMode == 9) {
                    key = _newClientKey;
                    byte[] b = Base64.decode(key);
                    if (b != null && b.length == 32) {
                        // key required for DH
                        clientAuth.add(name + ':' + key);
                    }
                }
            }
            int i = 0;
            for (String auth : clientAuth) {
                config.put(pfx + i, auth);
                i++;
            }
        }
    }

    /**
     * <p>Servers only.
     * Also sets/clears {@code i2cp.leaseSetType}.
     *
     * @param config the tunnel config properties to store the private key in
     * @param isBlinded true for a blinded lease set, which also stores the key
     *                  in i2cp.leaseSetPrivKey and sets lease set type 5
     * @since 0.9.41
     */
    private void addLeaseSetPrivKey(Properties config, boolean isBlinded) {
        // LS1 is AES, blinded is X25519, both are 32 random bytes.
        // we always store in i2cp.leaseSetKey where the UI can find it.
        // if blinded, we also store in i2cp.leaseSetPrivKey
        String opt = OPT + "i2cp.leaseSetKey";
        String bopt = OPT + "i2cp.leaseSetPrivKey";
        String b64 = config.getProperty(opt);
        if (b64 == null) {
            byte[] data = new byte[32];
            _context.random().nextBytes(data);
            b64 = Base64.encode(data);
            config.setProperty(opt, b64);
        }
        if (isBlinded) {
            config.setProperty(bopt, b64);
            config.put(OPT + "i2cp.leaseSetType", "5");
        } else {
            config.remove(bopt);
            config.remove(OPT + "i2cp.leaseSetType");
        }
    }

    /** <p>Options hidden from the tunnel config form. */
    private static final String[] _noShowOpts = {
        "inbound.length", "outbound.length", "inbound.lengthVariance", "outbound.lengthVariance",
        "inbound.backupQuantity", "outbound.backupQuantity", "inbound.quantity", "outbound.quantity",
        "inbound.nickname", "outbound.nickname", "i2p.streaming.connectDelay", "i2p.streaming.maxWindowSize",
        I2PTunnelIRCClient.PROP_DCC
        };
    /** <p>On/off options shown for client tunnels. */
    private static final String[] _booleanClientOpts = {
        "i2cp.reduceOnIdle", "i2cp.closeOnIdle", "i2cp.newDestOnResume", "persistentClientKey", "i2cp.delayOpen",
        I2PTunnelClientBase.PROP_USE_SSL,
        };
    /** <p>On/off options shown for proxy tunnels. */
    private static final String[] _booleanProxyOpts = {
        I2PTunnelHTTPClientBase.PROP_OUTPROXY_AUTH,
        I2PTunnelHTTPClientBase.PROP_USE_OUTPROXY_PLUGIN,
        I2PTunnelHTTPClient.PROP_USER_AGENT,
        I2PTunnelHTTPClient.PROP_REFERER,
        I2PTunnelHTTPClient.PROP_ACCEPT,
        I2PTunnelHTTPClient.PROP_BLOCK_CROSS_NETWORK,
        I2PTunnelHTTPClient.PROP_INTERNAL_SSL,
        I2PTunnelHTTPClient.PROP_SSL_SET
        };
    /** <p>On/off options shown for server tunnels. */
    private static final String[] _booleanServerOpts = {
        "i2cp.reduceOnIdle", "i2cp.encryptLeaseSet", PROP_ENABLE_ACCESS_LIST, PROP_ENABLE_BLACKLIST,
        I2PTunnelServer.PROP_USE_SSL,
        I2PTunnelHTTPServer.OPT_REJECT_INPROXY,
        I2PTunnelHTTPServer.OPT_REJECT_REFERER,
        I2PTunnelHTTPServer.OPT_REJECT_USER_AGENTS,
        I2PTunnelServer.PROP_UNIQUE_LOCAL,
        "shouldBundleReplyInfo",
        TunnelController.PROP_LIMITS_SET
        };
    /** <p>Valued options shown for client tunnels. */
    private static final String[] _otherClientOpts = {
        "i2cp.reduceIdleTime", "i2cp.reduceQuantity", "i2cp.closeIdleTime",
        "outproxyUsername", "outproxyPassword",
        I2PSOCKSTunnel.PROP_OUTPROXY_TYPE,
        I2PTunnelHTTPClient.PROP_JUMP_SERVERS,
        I2PTunnelHTTPClientBase.PROP_AUTH,
        I2PClient.PROP_SIGTYPE,
        I2PTunnelHTTPClient.PROP_SSL_OUTPROXIES,
        // following are mostly server but could also be persistent client
        "inbound.randomKey", "outbound.randomKey", "i2cp.leaseSetSigningPrivateKey", "i2cp.leaseSetPrivateKey",
        "i2cp.leaseSetEncType"
        };
    /** <p>Valued options shown for server tunnels. */
    private static final String[] _otherServerOpts = {
        "i2cp.reduceIdleTime", "i2cp.reduceQuantity", "i2cp.leaseSetKey", "i2cp.accessList",
         PROP_MAX_CONNS_MIN, PROP_MAX_CONNS_HOUR, PROP_MAX_CONNS_DAY,
         PROP_MAX_TOTAL_CONNS_MIN, PROP_MAX_TOTAL_CONNS_HOUR, PROP_MAX_TOTAL_CONNS_DAY,
         PROP_MAX_STREAMS, I2PClient.PROP_SIGTYPE,
         "inbound.randomKey", "outbound.randomKey", "i2cp.leaseSetSigningPrivateKey", "i2cp.leaseSetPrivateKey",
         I2PTunnelServer.PROP_ALT_PKF,
         "i2cp.leaseSetSecret", "i2cp.leaseSetType", "i2cp.leaseSetAuthType", "i2cp.leaseSetPrivKey",
        "i2cp.leaseSetEncType"
        };
    /** <p>Options specific to the http server tunnel. */
    private static final String[] _httpServerOpts = {
        I2PTunnelHTTPServer.OPT_POST_WINDOW,
        I2PTunnelHTTPServer.OPT_POST_BAN_TIME,
        I2PTunnelHTTPServer.OPT_POST_TOTAL_BAN_TIME,
        I2PTunnelHTTPServer.OPT_POST_MAX,
        I2PTunnelHTTPServer.OPT_POST_TOTAL_MAX,
        I2PTunnelHTTPServer.OPT_USER_AGENTS
        };

    /**
     * <p>Do NOT add these to noShoOpts, we must leave them in for HTTPClient, Connect, and SOCKS
     * so they will get migrated to MD5 / SHA256 digest authentication.
     */
    private static final String[] _otherProxyOpts = {
        "proxyUsername", "proxyPassword"
        };

    /**  <p>No show set. */
    static final Set<String> _noShowSet = new HashSet<>(128);
    /**  <p>Non proxy no show set. */
    static final Set<String> _nonProxyNoShowSet = new HashSet<>(4);
    static {
        _noShowSet.addAll(Arrays.asList(_noShowOpts));
        _noShowSet.addAll(Arrays.asList(_booleanClientOpts));
        _noShowSet.addAll(Arrays.asList(_booleanProxyOpts));
        _noShowSet.addAll(Arrays.asList(_booleanServerOpts));
        _noShowSet.addAll(Arrays.asList(_otherClientOpts));
        _noShowSet.addAll(Arrays.asList(_otherServerOpts));
        _noShowSet.addAll(Arrays.asList(_httpServerOpts));
        _nonProxyNoShowSet.addAll(Arrays.asList(_otherProxyOpts));
    }

    /**
     * <p>Writes the shared tunnel settings into the config.
     *
     * @param config the tunnel's properties
     */
    private void updateConfigGeneric(Properties config) {
        config.setProperty(TunnelController.PROP_TYPE, _type);
        if (_name != null)
            config.setProperty(TunnelController.PROP_NAME, _name);
        if (_description != null)
            config.setProperty(TunnelController.PROP_DESCR, _description);
        if (!_context.isRouterContext()) {
            if (_i2cpHost != null)
                config.setProperty(TunnelController.PROP_I2CP_HOST, _i2cpHost);
            if ( (_i2cpPort != null) && (!_i2cpPort.trim().isEmpty()) ) {
                config.setProperty(TunnelController.PROP_I2CP_PORT, _i2cpPort);
            } else {
                config.setProperty(TunnelController.PROP_I2CP_PORT, Integer.toString(I2PClient.DEFAULT_LISTEN_PORT));
            }
        }
        if (_privKeyFile != null)
            config.setProperty(TunnelController.PROP_FILE, _privKeyFile);

        if (_customOptions != null && !_customOptions.isEmpty()) {
            Map<String, String> custom = parseCustomOptions(_customOptions);
            for (Map.Entry<String, String> e : custom.entrySet()) {
                String key = e.getKey();
                if (_noShowSet.contains(key))
                    continue;
                // leave in for HTTP and Connect so it can get migrated to MD5
                // hide for SOCKS until migrated to MD5
                if ((!TunnelController.TYPE_HTTP_CLIENT.equals(_type)) &&
                    (!TunnelController.TYPE_CONNECT.equals(_type)) &&
                    _nonProxyNoShowSet.contains(key))
                    continue;
                String val = e.getValue();
                config.setProperty(OPT + key, val);
            }
        }

        config.setProperty(TunnelController.PROP_START, _startOnLoad + "");

        if (_startupDelayMin > 0 || _startupDelayMax > 0) {
            config.setProperty(TunnelController.PROP_STARTUP_DELAY_MIN, Integer.toString(_startupDelayMin));
            config.setProperty(TunnelController.PROP_STARTUP_DELAY_MAX, Integer.toString(_startupDelayMax));
        }

        if (_shutdownDelayMin > 0 || _shutdownDelayMax > 0) {
            config.setProperty(TunnelController.PROP_SHUTDOWN_DELAY_MIN, Integer.toString(_shutdownDelayMin));
            config.setProperty(TunnelController.PROP_SHUTDOWN_DELAY_MAX, Integer.toString(_shutdownDelayMax));
        }

        updateTunnelQuantities(config);
        if (_connectDelay)
            config.setProperty("option.i2p.streaming.connectDelay", "150");
        else
            config.setProperty("option.i2p.streaming.connectDelay", "0");
        if (TunnelController.isClient(_type) && _sharedClient) {
            config.setProperty("option.inbound.nickname", SHARED_CLIENT_NICKNAME);
            config.setProperty("option.outbound.nickname", SHARED_CLIENT_NICKNAME);
        } else if (_name != null) {
            config.setProperty("option.inbound.nickname", _name);
            config.setProperty("option.outbound.nickname", _name);
        }
        if ("interactive".equals(_profile))
            config.setProperty("option.i2p.streaming.profile", "2");
        else
            config.remove("option.i2p.streaming.profile");
    }

    /**
     * <p>Update tunnel quantities for the provided config from this TunnelConfig.
     *
     * @param config the properties to write into; a quantity is only set when it
     *               has been given a non-negative value
     */
    public void updateTunnelQuantities(Properties config) {
        if (_tunnelQuantity >= 0) {
            config.setProperty("option.inbound.quantity", Integer.toString(_tunnelQuantity));
            if (_tunnelQuantityOut < 0)
                _tunnelQuantityOut = _tunnelQuantity;
            config.setProperty("option.outbound.quantity", Integer.toString(_tunnelQuantityOut));
        }
        if (_tunnelDepth >= 0) {
            config.setProperty("option.inbound.length", Integer.toString(_tunnelDepth));
            if (_tunnelDepthOut < 0)
                _tunnelDepthOut = _tunnelDepth;
            config.setProperty("option.outbound.length", Integer.toString(_tunnelDepthOut));
        }
        if (_tunnelVariance >= -2) {
            config.setProperty("option.inbound.lengthVariance", Integer.toString(_tunnelVariance));
            if (_tunnelVarianceOut < -2)
                _tunnelVarianceOut = _tunnelVariance;
            config.setProperty("option.outbound.lengthVariance", Integer.toString(_tunnelVarianceOut));
        }
        if (_tunnelBackupQuantity >= 0) {
            config.setProperty("option.inbound.backupQuantity", Integer.toString(_tunnelBackupQuantity));
            if (_tunnelBackupQuantityOut < 0)
                _tunnelBackupQuantityOut = _tunnelBackupQuantity;
            config.setProperty("option.outbound.backupQuantity", Integer.toString(_tunnelBackupQuantityOut));
        }
    }

    /**
     * <p>Parse the args submitted in the custom options field.
     * <p>
     * Modified from {@link net.i2p.util.EepGet#parseAuthArgs}
     * Spaces or tabs separate args.
     * Args may be single- or double-quoted if they contain spaces or tabs.
     * There is no provision for escaping quotes.
     * A quoted string may not contain a quote of any kind.
     * Double quotes around values are stripped.
     * No quotes allowed for keys.
     * Keys without values, e.g. key= or key will be returned with "" for the value.
     *
     * @param args non-null
     * @return the parsed key-value pairs, empty if none; a key with no value
     *         maps to the empty string
     * @since 0.9.43
     */
    private static Map<String, String> parseCustomOptions(String args) {
        Map<String, String> rv = new HashMap<>(8);
        StringBuilder buf = new StringBuilder(32);
        boolean isQuoted = false;
        String key = null;
        for (int i = 0; i < args.length(); i++) {
            char c = args.charAt(i);
            switch (c) {
                case '\'':
                case '"':
                    if (isQuoted) {
                        // keys never quoted
                        if (key != null) {
                            rv.put(key, buf.toString().trim());
                            key = null;
                        }
                        buf.setLength(0);
                    }
                    isQuoted = !isQuoted;
                    break;

                case ' ':
                case '\r':
                case '\n':
                case '\t':
                case ',':
                    // whitespace - if we're in a quoted section, keep this as part of the quote,
                    // otherwise use it as a delim
                    if (isQuoted) {
                        buf.append(c);
                    } else {
                        if (key != null) {
                            if (!key.isEmpty())
                                rv.put(key, buf.toString().trim());
                            key = null;
                        } else {
                          String k = buf.toString().trim();
                          if (!k.isEmpty())
                              rv.put(k, "");
                        }
                        buf.setLength(0);
                    }
                    break;

                case '=':
                    if (isQuoted || key != null) {
                        buf.append(c);
                    } else {
                        key = buf.toString().trim();
                        buf.setLength(0);
                    }
                    break;

                default:
                    buf.append(c);
                    break;
            }
        }
        if (key != null) {
            if (!key.isEmpty())
                rv.put(key, buf.toString().trim());
        } else {
            key = buf.toString().trim();
            if (!key.isEmpty())
                rv.put(key, "");
        }
        return rv;
    }
}
