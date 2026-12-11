package net.i2p.router;

import static org.junit.Assert.assertEquals;

import java.util.Properties;

import org.junit.Test;

import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;

/**
 * <p>Reads the LeaseSet wire format out of a client's session options.
 *
 * <p>The tunnel pool needs this to decide whether dropping a lease makes its
 * LeaseSet new: a floodfill compares the earliest lease end only for a legacy
 * LeaseSet and the publish stamp for an LS2, so an LS2 pool that rotates spends a
 * working tunnel on a date nobody reads. The client states the format through the
 * I2CP option {@code i2cp.leaseSetType}; the router's own default is LS2, matching
 * {@code RequestLeaseSetMessageHandler}, which defaults to LS2 and overrides a
 * client that asks for the legacy format.
 *
 * @see ClientTunnelSettings#leaseSetType(Properties)
 * @since 0.9.72+
 */
public class ClientTunnelSettingsLeaseSetTypeTest {

    /** <p>The I2CP session option naming the published LeaseSet format. */
    private static final String LS_TYPE = "i2cp.leaseSetType";

    /**
     * <p>JUnit fixture object; each test builds its own settings, so the instance
     * carries no state.
     */
    public ClientTunnelSettingsLeaseSetTypeTest() {
    }

    /**
     * <p>Options with no format named read as the router's default, an LS2.
     */
    @Test
    public void noOptionPublishesAnLS2() {
        assertEquals(DatabaseEntry.KEY_TYPE_LS2,
                     ClientTunnelSettings.leaseSetType(new Properties()));
    }

    /**
     * <p>Missing options are not a defect, so they read as the default rather than as
     * the legacy format.
     */
    @Test
    public void nullOptionsPublishAnLS2() {
        assertEquals(DatabaseEntry.KEY_TYPE_LS2, ClientTunnelSettings.leaseSetType(null));
    }

    /**
     * <p>An encrypted or meta LeaseSet keeps its own key type — neither is compared by
     * lease dates.
     */
    @Test
    public void anEncryptedOrMetaLeaseSetIsKept() {
        Properties props = new Properties();
        props.setProperty(LS_TYPE, String.valueOf(DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2));
        assertEquals(DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2,
                     ClientTunnelSettings.leaseSetType(props));
        props.setProperty(LS_TYPE, String.valueOf(DatabaseEntry.KEY_TYPE_META_LS2));
        assertEquals(DatabaseEntry.KEY_TYPE_META_LS2,
                     ClientTunnelSettings.leaseSetType(props));
    }

    /**
     * <p>A client that asks for the legacy format is published as an LS2 anyway, the
     * override {@code RequestLeaseSetMessageHandler} applies, so the pool must not
     * rotate on the strength of that request.
     */
    @Test
    public void aLegacyRequestIsPublishedAsAnLS2() {
        Properties props = new Properties();
        props.setProperty(LS_TYPE, String.valueOf(DatabaseEntry.KEY_TYPE_LEASESET));
        assertEquals(DatabaseEntry.KEY_TYPE_LS2, ClientTunnelSettings.leaseSetType(props));
    }

    /**
     * <p>An unparsable option falls back to the default instead of leaving the pool on
     * the legacy path.
     */
    @Test
    public void anUnparsableOptionPublishesAnLS2() {
        Properties props = new Properties();
        props.setProperty(LS_TYPE, "encrypted");
        assertEquals(DatabaseEntry.KEY_TYPE_LS2, ClientTunnelSettings.leaseSetType(props));
    }

    /**
     * <p>The format read from the session options reaches both of the client's pools,
     * the one that assembles the LeaseSet and the one that carries its traffic.
     */
    @Test
    public void bothPoolsLearnThePublishedFormat() {
        Properties props = new Properties();
        props.setProperty(LS_TYPE, String.valueOf(DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2));
        ClientTunnelSettings settings = new ClientTunnelSettings(new Hash());
        settings.readFromProperties(props);
        assertEquals(DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2,
                     settings.getInboundSettings().getLeaseSetType());
        assertEquals(DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2,
                     settings.getOutboundSettings().getLeaseSetType());
    }

    /**
     * <p>A pool built without client options keeps the legacy behaviour, so gating
     * rotation on the format cannot silently disable it for a pool that has never
     * been told otherwise.
     */
    @Test
    public void aPoolWithoutClientOptionsStaysOnTheLegacyPath() {
        assertEquals(DatabaseEntry.KEY_TYPE_LEASESET,
                     new TunnelPoolSettings(true).getLeaseSetType());
    }
}
