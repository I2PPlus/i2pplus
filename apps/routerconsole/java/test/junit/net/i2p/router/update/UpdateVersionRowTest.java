package net.i2p.router.update;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/**
 * <p>The rows the update manager writes about versions it has heard about.
 * <p>The notification row measured 130 columns: the item was one run under an {@code Item:}
 * label that held two more values inside it, and a {@code VersionAvailable} renders itself with
 * every source URL it holds, so the installed version - the half that says whether anything
 * needs doing - sat past the end of the page. The "already installed" family had no finding at
 * all, just an item, a version and a past participle.
 *
 * @since 0.9.72+
 */
public class UpdateVersionRowTest {

    /**
     * <p>A fixture group for the update version rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public UpdateVersionRowTest() {}

    /**
     * <p>A plugin item as {@code UpdateItem.segments()} labels it.
     *
     * @return the two labelled segments, never null
     */
    private static List<String> item() {
        return Arrays.asList("Item: PLUGIN", "Plugin: SusiDNS");
    }

    /**
     * <p>The live fixture: a version that renders itself with three source URLs. The
     * version is cut to what one line holds and the installed version stays on the row.
     */
    @Test
    public void theMeasuredNotificationRowStaysInsideThePage() {
        String version = "Version 0.9.71 HTTP=[http://6pdtwq3vyg5a3vn3.on/http://id.suon5l7i.on/" +
                         "http://fwva4lvmqwq3l5eb.on/] ";
        String row = ConsoleUpdateManager.versionRow("New version available", item(), version,
                                                     "Version 0.9.70");
        for (String line : row.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
        assertTrue(row, row.startsWith("New version available -> * Item: PLUGIN"));
        assertTrue(row, row.contains("Plugin: SusiDNS"));
        assertTrue(row, row.contains("Installed: Version 0.9.70"));
        assertTrue(row, row.contains("..."));
    }

    /**
     * <p>A version that fits the line is not cut, and an item with nothing installed
     * against it carries no empty Installed segment.
     */
    @Test
    public void aShortVersionIsNotCutAndNothingInstalledIsNotPrinted() {
        String row = ConsoleUpdateManager.versionRow("Already installed", item(),
                                                     "Version 0.9.70", null);
        assertTrue(row, row.contains("Version: Version 0.9.70"));
        assertTrue(row, !row.contains("Installed:"));
        assertTrue(row, !row.contains("null"));
        assertEquals(row, 1, row.split("\n").length);
    }

    /**
     * <p>A new source is recorded against the version it belongs to, with the method it
     * belongs to beside it - the old row buried both in a sentence.
     */
    @Test
    public void aNewSourceNamesTheVersionAndTheMethod() {
        String row = ConsoleUpdateManager.sourceRow(item(), "0.9.71",
                                                    "http://6pdtwq3vyg5a3vn3.on/", "HTTP");
        for (String line : row.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
        assertTrue(row, row.startsWith("Adding an update source -> Recording it"));
        assertTrue(row, row.contains("Source: http://6pdtwq3vyg5a3vn3.on/"));
        assertTrue(row, row.contains(" * Method: HTTP"));
    }

    /**
     * <p>A row that names an item and an outcome gives the reason for not acting as a
     * labelled segment, not a clause after a comma.
     */
    @Test
    public void aRefusalGivesItsReasonAsASegment() {
        String row = ConsoleUpdateManager.itemRow("Not updating the update", item(),
                                                  "Update disabled or already in progress");
        for (String line : row.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
        assertTrue(row, row.startsWith("Not updating the update -> * Item: PLUGIN"));
        assertTrue(row, row.contains("Update disabled or already in progress"));
    }
}
