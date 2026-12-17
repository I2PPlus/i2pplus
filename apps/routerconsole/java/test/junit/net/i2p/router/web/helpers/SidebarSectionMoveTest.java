package net.i2p.router.web.helpers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import org.junit.Test;

/**
 * <p>The sidebar section move keeps the positions it was given.
 *
 * <p>The move on the sidebar configuration page swapped a posted position with
 * <code>position + 1</code> by literal number, so any position that was not in
 * the map read as a null section and was written back as one. A delete leaves
 * gaps in the positions, and a posted position outside the map added one, so a
 * form naming a section the page never rendered stored "null" in
 * <code>routerconsole.summarybar.default</code> - a value the sidebar then tries
 * to render as a section.
 *
 * @since 0.9.72+
 */
public class SidebarSectionMoveTest {

    /**
     * <p>Builds nothing - the move under test is a static of
     * {@link ConfigSidebarHandler} and its inputs are passed in as arguments.
     */
    public SidebarSectionMoveTest() {
    }

    /**
     * <p>Returns sections at positions 0, 1 and 2.
     *
     * @return the sections to move one of
     */
    private static TreeMap<Integer, String> threeSections() {
        TreeMap<Integer, String> sections = new TreeMap<>();
        sections.put(0, "Status");
        sections.put(1, "RouterInfo");
        sections.put(2, "Peers");
        return sections;
    }

    /**
     * <p>Positions and section names as <code>position=name</code>, for a
     * readable assertion on the whole map rather than one cell of it.
     *
     * @param sections the sections to describe
     * @return the map contents in position order
     */
    private static String render(Map<Integer, String> sections) {
        StringBuilder buf = new StringBuilder(64);
        for (Map.Entry<Integer, String> e : sections.entrySet()) {
            if (buf.length() > 0) {buf.append(' ');}
            buf.append(e.getKey()).append('=').append(e.getValue());
        }
        return buf.toString();
    }

    /** <p>Down moves the section one position and returns where it landed.</p> */
    @Test
    public void downMovesOnePosition() {
        TreeMap<Integer, String> sections = threeSections();
        assertEquals(1, ConfigSidebarHandler.applySectionMove(sections, 0, "down"));
        assertEquals("0=RouterInfo 1=Status 2=Peers", render(sections));
    }

    /** <p>Up moves the section one position the other way.</p> */
    @Test
    public void upMovesOnePosition() {
        TreeMap<Integer, String> sections = threeSections();
        assertEquals(1, ConfigSidebarHandler.applySectionMove(sections, 2, "up"));
        assertEquals("0=Status 1=Peers 2=RouterInfo", render(sections));
    }

    /** <p>Top and bottom travel the whole length of the list.</p> */
    @Test
    public void topAndBottomTravelTheWholeList() {
        TreeMap<Integer, String> sections = threeSections();
        assertEquals(0, ConfigSidebarHandler.applySectionMove(sections, 2, "top"));
        assertEquals("0=Peers 1=Status 2=RouterInfo", render(sections));
        assertEquals(2, ConfigSidebarHandler.applySectionMove(sections, 0, "bottom"));
        assertEquals("0=Status 1=RouterInfo 2=Peers", render(sections));
    }

    /**
     * <p>A section already at the end cannot move further, and the map is left
     * exactly as it was - the old code walked past the end and stored a null.
     */
    @Test
    public void aSectionAtTheEndDoesNotMove() {
        TreeMap<Integer, String> sections = threeSections();
        assertEquals(-1, ConfigSidebarHandler.applySectionMove(sections, 2, "bottom"));
        assertEquals(-1, ConfigSidebarHandler.applySectionMove(sections, 2, "down"));
        assertEquals(-1, ConfigSidebarHandler.applySectionMove(sections, 0, "top"));
        assertEquals(-1, ConfigSidebarHandler.applySectionMove(sections, 0, "up"));
        assertEquals("0=Status 1=RouterInfo 2=Peers", render(sections));
    }

    /**
     * <p>A delete leaves gaps in the positions, and a move across a gap keeps
     * the positions that exist: the section swaps with its neighbour in order,
     * not with the position number one higher.
     */
    @Test
    public void aGappedMapKeepsItsPositions() {
        TreeMap<Integer, String> sections = new TreeMap<>();
        sections.put(0, "Status");
        sections.put(2, "RouterInfo");
        sections.put(5, "Peers");
        assertEquals(2, ConfigSidebarHandler.applySectionMove(sections, 0, "down"));
        assertEquals("0=RouterInfo 2=Status 5=Peers", render(sections));
        assertEquals(5, ConfigSidebarHandler.applySectionMove(sections, 2, "bottom"));
        assertEquals("0=RouterInfo 2=Peers 5=Status", render(sections));
        assertEquals(new ArrayList<>(Arrays.asList(0, 2, 5)),
                     new ArrayList<>(sections.keySet()));
    }

    /**
     * <p>A posted position the page never rendered moves nothing and stores
     * nothing. This is the crafted form: <code>move_9_down</code> against a
     * three-section sidebar used to write two null sections into the config.
     */
    @Test
    public void aPositionNotInTheMapStoresNothing() {
        TreeMap<Integer, String> sections = threeSections();
        assertEquals(-1, ConfigSidebarHandler.applySectionMove(sections, 9, "down"));
        assertEquals(-1, ConfigSidebarHandler.applySectionMove(sections, -3, "top"));
        assertEquals("0=Status 1=RouterInfo 2=Peers", render(sections));
        for (String value : sections.values()) {
            assertFalse("no null section stored: " + render(sections), value == null);
        }
    }

    /** <p>A direction the page does not post is not applied.</p> */
    @Test
    public void anUnknownDirectionMovesNothing() {
        TreeMap<Integer, String> sections = threeSections();
        assertEquals(-1, ConfigSidebarHandler.applySectionMove(sections, 0, "sideways"));
        assertEquals(-1, ConfigSidebarHandler.applySectionMove(sections, 0, ""));
        assertEquals("0=Status 1=RouterInfo 2=Peers", render(sections));
    }

    /** <p>One section cannot move at all, in any direction.</p> */
    @Test
    public void aSingleSectionCannotMove() {
        TreeMap<Integer, String> sections = new TreeMap<>();
        sections.put(0, "Status");
        for (String dir : new String[] {"top", "up", "down", "bottom"}) {
            assertEquals(dir, -1, ConfigSidebarHandler.applySectionMove(sections, 0, dir));
        }
        assertTrue(sections.containsKey(0));
        assertEquals("0=Status", render(sections));
    }
}
