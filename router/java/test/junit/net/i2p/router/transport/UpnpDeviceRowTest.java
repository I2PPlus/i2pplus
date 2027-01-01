package net.i2p.router.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The rows the UPnP transport writes about the devices it finds.
 * <p>The setting row ran 111 to 133 columns - "To always use Linksys WRT54G at 192.168.1.2,
 * add the ignore property to advanced configuration and restart" - and the router wrote the one
 * event as three separate log rows, the finding alone on the first and a row per device after
 * it. The replacement row measured 150 columns with both devices, their LAN addresses and their
 * external addresses all in one sentence with no separators.
 *
 * @since 0.9.72+
 */
public class UpnpDeviceRowTest {

    /**
     * <p>A fixture group for the UPnP device rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public UpnpDeviceRowTest() {}

    /**
     * <p>A device the router has started using: named, addressed, identified, with the
     * lease it grants as a duration rather than a bare count of seconds.
     */
    @Test
    public void aFoundDeviceIsNamedByItsOwnLabels() {
        String row = UPnP.deviceRow("Linksys WRT54G", "192.168.1.2",
                                    "uuid:7d8be9c4-0e0a-4b1c-9c1a-2f3d4e5f6a7b", 86400);
        for (String line : row.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
        assertTrue(row, row.startsWith("UPnP device found -> Talking to it"));
        assertTrue(row, row.contains("Device: Linksys WRT54G"));
        assertTrue(row, row.contains("Address: 192.168.1.2"));
        assertTrue(row, row.contains("Lease: 24h"));
    }

    /**
     * <p>A device with no friendly name and no lease carries no empty segments - the
     * second device found is often unnamed.
     */
    @Test
    public void anUnnamedDeviceCarriesNoEmptySegments() {
        String row = UPnP.deviceRow(null, "", "uuid:00000000-0000-0000-0000-000000000001");
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, !row.contains("Device:"));
        assertTrue(row, !row.contains("Address:"));
        assertTrue(row, row.contains("Identifier: uuid:00000000-0000-0000-0000-000000000001"));
    }

    /**
     * <p>The setting a reader has to type is a labelled value, not the tail of a
     * sentence, and the device it keeps is named beside it.
     */
    @Test
    public void theSettingIsAValueNotASentence() {
        String row = UPnP.ignoreRow("Linksys WRT54G", "192.168.1.2",
                                    "uuid:7d8be9c4-0e0a-4b1c-9c1a-2f3d4e5f6a7b");
        for (String line : row.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
        assertTrue(row, row.startsWith("Multiple UPnP devices found -> To keep this one, set it"));
        assertTrue(row, row.contains("Keep: Linksys WRT54G"));
        assertTrue(row, row.contains("Setting: i2np.upnp.ignore=uuid:7d8be9c4-0e0a-4b1c-9c1a-2f3d4e5f6a7b"));
    }

    /**
     * <p>A replacement names both devices and both external addresses, each under its
     * own label - the old row ran the five values together in one sentence.
     */
    @Test
    public void aReplacementNamesBothDevices() {
        String row = UPnP.replaceRow("Linksys WRT54G IGD", "192.168.1.2", "203.0.113.7",
                                     "Fritz!Box 7590", "192.168.1.10",
                                     "uuid:1c9cfc8c-1a2b-3c4d-5e6f-7a8b9c0d1e2f", "203.0.113.9");
        for (String line : row.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
        assertTrue(row, row.startsWith("A better UPnP device appeared -> Replacing the old one"));
        assertTrue(row, row.contains("Dropped: Linksys WRT54G IGD"));
        assertTrue(row, row.contains("Dropped external: 203.0.113.7"));
        assertTrue(row, row.contains("Using: Fritz!Box 7590"));
        assertTrue(row, row.contains("External: 203.0.113.9"));
    }
}
