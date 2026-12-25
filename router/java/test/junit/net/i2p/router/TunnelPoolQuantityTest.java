package net.i2p.router;

import static org.junit.Assert.assertEquals;

import java.util.Properties;

import org.junit.Test;

/**
 * <p>How many tunnels a pool may be told to keep.
 *
 * <p>The quantity and backupQuantity pool properties, and the same two fields on the
 * tunnel config page, were read straight through as ints. Nothing bounded them, so a
 * config line of {@code tunnel.client_01.quantity = 500} asked the router for 500
 * client tunnels, each of them four hops of other people's capacity, and the pool spent
 * its life issuing builds that never complete while the console showed the number the
 * config file had been handed.
 *
 * @since 0.9.72+
 */
public class TunnelPoolQuantityTest {

    /** <p>The largest tunnel count a pool accepts. */
    private static final int MAX = 16;

    /**
     * <p>Builds nothing - the settings object takes its values from the setters and
     * from a properties map, neither of which needs a running router.
     */
    public TunnelPoolQuantityTest() {
    }

    /**
     * <p>A tunnel count below one is not a pool at all - a pool that keeps no tunnels
     * up is a pool that is not running - so the floor is one tunnel, and it catches both
     * a blank form field, which arrives as zero, and a negative number.
     */
    @Test
    public void aPoolAlwaysKeepsAtLeastOneTunnel() {
        assertEquals(1, TunnelPoolSettings.clampQuantity(0));
        assertEquals(1, TunnelPoolSettings.clampQuantity(-1));
        assertEquals(1, TunnelPoolSettings.clampQuantity(Integer.MIN_VALUE));
        assertEquals(1, TunnelPoolSettings.clampQuantity(1));
    }

    /**
     * <p>The ceiling is the same on both sides of the range and for both fields: sixteen
     * tunnels, so a value typed an order of magnitude too large is read as the ceiling
     * rather than as a build storm.
     */
    @Test
    public void theCeilingIsSixteenTunnels() {
        assertEquals(MAX, TunnelPoolSettings.clampQuantity(MAX));
        assertEquals(MAX, TunnelPoolSettings.clampQuantity(MAX + 1));
        assertEquals(MAX, TunnelPoolSettings.clampQuantity(500));
        assertEquals(MAX, TunnelPoolSettings.clampQuantity(Integer.MAX_VALUE));
        assertEquals(MAX, TunnelPoolSettings.clampBackupQuantity(MAX + 1));
        assertEquals(MAX, TunnelPoolSettings.clampBackupQuantity(Integer.MAX_VALUE));
    }

    /**
     * <p>A pool may keep no spares waiting - that is the shipped default - so the backup
     * floor is zero, one below the floor for tunnels kept up.
     */
    @Test
    public void noBackupTunnelsIsALegalAnswer() {
        assertEquals(0, TunnelPoolSettings.clampBackupQuantity(0));
        assertEquals(0, TunnelPoolSettings.clampBackupQuantity(-1));
        assertEquals(0, TunnelPoolSettings.clampBackupQuantity(Integer.MIN_VALUE));
        assertEquals(3, TunnelPoolSettings.clampBackupQuantity(3));
    }

    /**
     * <p>The setters clamp as well as the config parser, because the tunnel config page
     * writes these two fields through them and a form value is no more trustworthy than
     * a config line.
     */
    @Test
    public void theSettersClampToo() {
        TunnelPoolSettings settings = new TunnelPoolSettings(true);
        settings.setQuantity(0);
        assertEquals(1, settings.getQuantity());
        settings.setQuantity(500);
        assertEquals(MAX, settings.getQuantity());
        settings.setQuantity(4);
        assertEquals(4, settings.getQuantity());
        settings.setBackupQuantity(-5);
        assertEquals(0, settings.getBackupQuantity());
        settings.setBackupQuantity(99);
        assertEquals(MAX, settings.getBackupQuantity());
    }

    /**
     * <p>The config-file path is the one that used to be unbounded. A pool read from a
     * properties map lands inside the range, and a pool that never mentions the options
     * keeps its defaults - two tunnels up, none waiting.
     */
    @Test
    public void aConfiguredPoolLandsInsideTheRange() {
        Properties props = new Properties();
        props.setProperty("tunnel.client_01.quantity", "500");
        props.setProperty("tunnel.client_01.backupQuantity", "-5");
        TunnelPoolSettings settings = new TunnelPoolSettings(true);
        settings.readFromProperties("tunnel.client_01.", props);
        assertEquals(MAX, settings.getQuantity());
        assertEquals(0, settings.getBackupQuantity());

        props.clear();
        props.setProperty("tunnel.client_01.quantity", "3");
        props.setProperty("tunnel.client_01.backupQuantity", "2");
        settings.readFromProperties("tunnel.client_01.", props);
        assertEquals(3, settings.getQuantity());
        assertEquals(2, settings.getBackupQuantity());

        TunnelPoolSettings defaults = new TunnelPoolSettings(true);
        assertEquals(TunnelPoolSettings.DEFAULT_QUANTITY, defaults.getQuantity());
        assertEquals(TunnelPoolSettings.DEFAULT_BACKUP_QUANTITY, defaults.getBackupQuantity());
    }
}
