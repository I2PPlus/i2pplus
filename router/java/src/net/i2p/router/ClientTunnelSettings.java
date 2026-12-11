package net.i2p.router;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import java.util.Map;
import java.util.Properties;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;

/**
 * <p>Wrap up the client settings specifying their tunnel criteria.
 *
 */
public class ClientTunnelSettings {
    /** <p>I2CP session option naming the LeaseSet format the client publishes. */
    private static final String PROP_LS_TYPE = "i2cp.leaseSetType";
    /** <p>Settings for the client's inbound tunnels. */
    private final TunnelPoolSettings _inboundSettings;
    /** <p>Settings for the client's outbound tunnels. */
    private final TunnelPoolSettings _outboundSettings;

    /**
     * <p>Create tunnel settings for the given destination.
     *
     * @param dest the destination hash
     */
    public ClientTunnelSettings(Hash dest) {
        _inboundSettings = new TunnelPoolSettings(dest, true);
        _outboundSettings = new TunnelPoolSettings(dest, false);
    }

    /**
     * <p>Get the settings for the client's inbound tunnel pool.
     *
     * @return the settings, created with the destination and never null
     */
    public TunnelPoolSettings getInboundSettings() { return _inboundSettings; }
    /**
     * <p>Get the settings for the client's outbound tunnel pool.
     *
     * @return the settings, created with the destination and never null
     */
    public TunnelPoolSettings getOutboundSettings() { return _outboundSettings; }

    /**
     * <p>Load settings from the given properties, including which LeaseSet format
     * this client publishes.
     *
     * @param props the properties to load from
     */
    public void readFromProperties(Properties props) {
        _inboundSettings.readFromProperties("inbound.", props);
        _outboundSettings.readFromProperties("outbound.", props);
        int type = leaseSetType(props);
        _inboundSettings.setLeaseSetType(type);
        _outboundSettings.setLeaseSetType(type);
    }

    /**
     * <p>The LeaseSet format the client will publish for this destination, read
     * from the I2CP session option {@code i2cp.leaseSetType}.
     * <p>An LS2 is what a modern client publishes: the option is absent for the
     * common case, and a client that asks for the legacy format is overridden to
     * LS2 — see {@code RequestLeaseSetMessageHandler.requiresLS2()}, whose
     * {@code _ls2Type} defaults to LS2 the same way. Only a legacy LeaseSet is
     * compared by its earliest lease end, so reading this as legacy when the client
     * really publishes an LS2 costs the pool a healthy tunnel on every republish.
     *
     * @param props the client's session options, may be null
     * @return a {@link DatabaseEntry} key type, never the legacy type unless the
     *         client really does publish one
     * @since 0.9.72+
     */
    static int leaseSetType(Properties props) {
        String val = props == null ? null : props.getProperty(PROP_LS_TYPE);
        if (val == null) {return DatabaseEntry.KEY_TYPE_LS2;}
        try {
            int type = Integer.parseInt(val.trim());
            if (type == DatabaseEntry.KEY_TYPE_LEASESET) {
                return DatabaseEntry.KEY_TYPE_LS2;
            }
            return type;
        } catch (NumberFormatException e) {
            return DatabaseEntry.KEY_TYPE_LS2;
        }
    }

    /**
     * <p>Writes both pools' settings into the properties.
     *
     * @param props where the settings are written
     */
    private void writeToProperties(Properties props) {
        if (props == null) return;
        _inboundSettings.writeToProperties("inbound.", props);
        _outboundSettings.writeToProperties("outbound.", props);
    }

    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder();
        Properties p = new Properties();
        writeToProperties(p);
        buf.append("\n* Client tunnel settings:");
        for (Map.Entry<Object, Object> entry : p.entrySet()) {
            String name = (String) entry.getKey();
            String val  = (String) entry.getValue();
            buf.append("\n* ").append(name).append(" = ").append(val);
        }
        return buf.toString();
    }
}
