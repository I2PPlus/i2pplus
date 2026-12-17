package net.i2p.router.web.helpers;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import net.i2p.data.DataHelper;
import net.i2p.router.web.CSSHelper;
import net.i2p.router.web.FormHandler;
import net.i2p.I2PAppContext;

/**
 * <p>Simple sidebar configuration handler.
 *
 * @since 0.9.1
 */
public class ConfigSidebarHandler extends FormHandler {
    /** <p>ConfigSidebarHandler default constructor. */
    public ConfigSidebarHandler() {
        super();
    }

    /** <p>Form field prefix of the section ordering. */
    private static final String ORDER_PREFIX = "order_";
    /** <p>Form field prefix of the section deletions. */
    private static final String DELETE_PREFIX = "delete_";
    /** <p>Form field prefix of the section moves. */
    private static final String MOVE_PREFIX = "move_";

    /**
     * <p>Processes the form submission from the sidebar configuration page.
     * Handles add, delete, move, save order, and restore defaults actions.
     * Delegates to helper methods as appropriate.
     */
    @Override
    protected void processForm() {
        String action = resolveEffectiveAction(_action, _settings);
        if (action == null) {
            return;
        }
        I2PAppContext ctx = I2PAppContext.getGlobalContext();

        boolean adding = "additem".equals(action);
        boolean deleting = "deleteitems".equals(action);
        boolean moving = action.startsWith(MOVE_PREFIX);

        boolean unifiedSidebar = ctx.getBooleanProperty("routerconsole.unifiedSidebar");
        boolean stickySidebar = ctx.getBooleanProperty("routerconsole.stickySidebar");

        if ("savesidebar".equals(action)) {handleSave(unifiedSidebar, stickySidebar);}
        else if ("savegraph".equals(action)) {handleGraphSave();}
        else if ("restorefull".equals(action)) {restoreDefault(true);}
        else if ("restoremin".equals(action)) {restoreDefault(false);}
        else if (adding || deleting || moving) {moveSection(action);}
    }

    /**
     * <p>Saves the sidebar settings from the form.
     *
     * @param currentUnifiedSidebar true if the unified sidebar is on now
     * @param currentStickySidebar true if the sticky sidebar is on now
     */
    private void handleSave(boolean currentUnifiedSidebar, boolean currentStickySidebar) {
        Map<String, String> toAdd = new HashMap<>(4);
        try {
            int refreshInterval = parseRefreshInterval(getJettyString("refreshInterval"));
            if (refreshInterval == 0) {
                toAdd.put(CSSHelper.PROP_DISABLE_REFRESH, "true");
                toAdd.put(CSSHelper.PROP_REFRESH, CSSHelper.DEFAULT_REFRESH);
            } else {
                toAdd.put(CSSHelper.PROP_DISABLE_REFRESH, "false");
                toAdd.put(CSSHelper.PROP_REFRESH, Integer.toString(refreshInterval));
            }

            boolean submittedUnifiedSidebar = "true".equals(getJettyStringOrDefault("unifiedSidebar", "false"));
            if (submittedUnifiedSidebar != currentUnifiedSidebar) {
                toAdd.put("routerconsole.unifiedSidebar", Boolean.toString(submittedUnifiedSidebar));
            }

            boolean submittedStickySidebar = "true".equals(getJettyStringOrDefault("stickySidebar", "false"));
            if (submittedStickySidebar != currentStickySidebar) {
                toAdd.put("routerconsole.stickySidebar", Boolean.toString(submittedStickySidebar));
            }

            if (!toAdd.isEmpty()) {
                addFormNotice(_t("Sidebar preferences updated"), true);
                _context.router().saveConfig(toAdd, null);
            }
        } catch (NumberFormatException e) {
            addFormError(_t("Refresh interval must be a number"), true);
        }
    }

    /** <p>Saves the sidebar graph settings. */
    private void handleGraphSave() {
        Map<String, String> toAdd = new HashMap<>(4);
        boolean legacy = "true".equals(getJettyStringOrDefault("sidebarGraphLegacy", "false"));
        toAdd.put(CSSHelper.PROP_SIDEBAR_GRAPH_LEGACY, Boolean.toString(legacy));

        boolean split = "true".equals(getJettyStringOrDefault("sidebarGraphSplit", "true"));
        toAdd.put(CSSHelper.PROP_SIDEBAR_GRAPH_SPLIT, Boolean.toString(split));

        String direction = getJettyStringOrDefault("sidebarGraphDirection", "rtl");
        toAdd.put(CSSHelper.PROP_SIDEBAR_GRAPH_DIRECTION, "ltr".equals(direction) ? "ltr" : "rtl");

        boolean scroll = "true".equals(getJettyStringOrDefault("sidebarGraphContinuous", "false"));
        toAdd.put(CSSHelper.PROP_SIDEBAR_GRAPH_CONTINUOUS, Boolean.toString(scroll));

        try {
            int minutes = Integer.parseInt(getJettyStringOrDefault("sidebarGraphMinutes", "20"));
            minutes = Math.max(2, Math.min(30, minutes));
            toAdd.put(CSSHelper.PROP_SIDEBAR_GRAPH_MINUTES, Integer.toString(minutes));
        } catch (NumberFormatException e) {
            toAdd.put(CSSHelper.PROP_SIDEBAR_GRAPH_MINUTES, "20");
        }

        _context.router().saveConfig(toAdd, null);
        addFormNotice(_t("Graph preferences updated"), true);
    }

    /**
     * <p>Parses the graph refresh interval from the form.
     *
     * @param refreshStr the string from the form
     * @return the interval, in seconds
     * @throws NumberFormatException if it is not a number
     */
    private int parseRefreshInterval(String refreshStr) throws NumberFormatException {
        int refresh = Integer.parseInt(refreshStr);
        if (refresh < 0) {return 0;}
        return refresh;
    }

    /**
     * <p>Reads a Jetty config value.
     *
     * @param key the config key
     * @param defaultVal the value to use if unset
     * @return the value in use
     */
    private String getJettyStringOrDefault(String key, String defaultVal) {
        String val = getJettyString(key);
        return val != null ? val : defaultVal;
    }

    /**
     * <p>Restores the default sidebar settings.
     *
     * @param full true to restore the sections as well
     */
    private void restoreDefault(boolean full) {
        String prop = SidebarHelper.PROP_SUMMARYBAR + "default";
        String value = isAdvanced() ? (full ? SidebarHelper.DEFAULT_FULL_ADVANCED : SidebarHelper.DEFAULT_MINIMAL_ADVANCED)
                                    : (full ? SidebarHelper.DEFAULT_FULL : SidebarHelper.DEFAULT_MINIMAL);
        _context.router().saveConfig(prop, value);
        addFormNotice(_t(full ? "Full sidebar defaults restored." : "Minimal sidebar defaults restored."), true);
    }

    /**
     * <p>Moves, adds, deletes, or saves sidebar sections ordering based on the
     * requested action.
     * Updates the sidebar sections order and persists the changes.
     *
     * @param action the resolved action value: additem, deleteitems, or
     *               move_N_direction
     */
    public void moveSection(String action) {
        boolean adding = "additem".equals(action);
        boolean deleting = "deleteitems".equals(action);
        boolean moving = action.startsWith(MOVE_PREFIX);

        TreeMap<Integer, String> sections = new TreeMap<>();

        for (Object o : _settings.keySet()) {
            if (!(o instanceof String)) {continue;}
            String k = (String) o;
            if (!k.startsWith(ORDER_PREFIX)) {continue;}
            String v = getJettyString(k);
            String keyTrimmed = k.substring(ORDER_PREFIX.length());
            int underscoreIndex = keyTrimmed.indexOf('_');
            if (underscoreIndex == -1) {continue;}
            k = keyTrimmed.substring(underscoreIndex + 1);
            try {
                int order = Integer.parseInt(v);
                sections.put(order, k);
            } catch (NumberFormatException e) {
                addFormError(_t("Order must be an integer"), true);
                return;
            }
        }

        if (adding) {handleAddSection(sections);}
        else if (deleting) {handleDeleteSections(sections);}
        else if (moving) {handleMoveSection(sections);}

        SidebarHelper.saveSummaryBarSections(_context, "default", sections);
        addFormNotice(_t("Saved order of sections.") + " " + _t("Sidebar will refresh shortly."), true);
    }

    /**
     * <p>Adds a sidebar section from the form.
     *
     * @param sections the current sections, by position
     */
    private void handleAddSection(Map<Integer, String> sections) {
        String name = getJettyString("name");
        if (name == null || name.isEmpty()) {
            addFormError(_t("No section selected"), true);
            return;
        }
        String orderStr = getJettyString("order");
        if (orderStr == null || orderStr.isEmpty()) {
            addFormError(_t("No order entered"), true);
            return;
        }
        name = DataHelper.escapeHTML(name);
        orderStr = DataHelper.escapeHTML(orderStr);
        try {
            int order = Integer.parseInt(orderStr);
            sections.put(order, name);
            addFormNotice(_t("Added") + ": " + name);
        } catch (NumberFormatException e) {
            addFormError(_t("Order must be an integer"), true);
        }
    }

    /**
     * <p>Deletes the sections marked in the form.
     *
     * @param sections the current sections, by position
     */
    private void handleDeleteSections(Map<Integer, String> sections) {
        Set<Integer> toDelete = new HashSet<>();
        for (Object o : _settings.keySet()) {
            if (!(o instanceof String)) {continue;}
            String k = (String) o;
            if (!k.startsWith(DELETE_PREFIX)) {continue;}
            k = k.substring(DELETE_PREFIX.length());
            try {
                int keyInt = Integer.parseInt(k);
                toDelete.add(keyInt);
            } catch (NumberFormatException e) { /* ignored */ }
        }
        Iterator<Map.Entry<Integer, String>> iter = sections.entrySet().iterator();
        while (iter.hasNext()) {
            Map.Entry<Integer, String> e = iter.next();
            if (toDelete.contains(e.getKey())) {
                addFormNotice(_t("Removed") + ": " + e.getValue(), true);
                iter.remove();
            }
        }
    }

    /**
     * <p>Moves one sidebar section.
     *
     * @param sections the current sections, by position
     */
    private void handleMoveSection(TreeMap<Integer, String> sections) {
        String[] parts = DataHelper.split(_action, "_");
        // The button posts move_<position>_<direction>, so a short action is a
        // crafted or truncated form, not one the page renders.
        if (parts.length < 3) {
            addFormError(_t("No section selected"), true);
            return;
        }
        int from;
        try {
            from = Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            addFormError(_t("Order must be an integer"), true);
            return;
        }
        int to = applySectionMove(sections, from, parts[2]);
        if (to < 0) {
            addFormError(_t("Section cannot be moved"), true);
        } else {
            addFormNotice(_t("Moved") + ": " + sections.get(to), true);
        }
    }

    /**
     * <p>Applies one section move by re-ordering the values across the positions
     * already in the map, and returns the position the section moved to.
     * <p>The positions are never changed, only which section sits at each of
     * them. The old code swapped <code>from</code> with <code>from + 1</code> by
     * literal position, so a position that is not in the map was read as a null
     * section and written straight back: a delete leaves gaps in the positions,
     * and a posted position outside the map added one, so a form naming a
     * section the page never rendered stored "null" in
     * <code>routerconsole.summarybar.default</code>.
     *
     * @param sections the current sections, by position, modified in place
     * @param from the position of the section to move
     * @param direction one of <code>top</code>, <code>up</code>,
     *                  <code>down</code> or <code>bottom</code>
     * @return the position the section moved to, or -1 if there is nothing at
     *         <code>from</code> or the section cannot move that way
     * @since 0.9.72+
     */
    static int applySectionMove(TreeMap<Integer, String> sections, int from, String direction) {
        if (!sections.containsKey(from)) {return -1;}
        Integer to;
        switch (direction) {
            case "top":
                to = sections.firstKey();
                break;
            case "up":
                to = sections.lowerKey(from);
                break;
            case "down":
                to = sections.higherKey(from);
                break;
            case "bottom":
                to = sections.lastKey();
                break;
            default:
                return -1;
        }
        if (to == null || to.equals(from)) {return -1;}
        List<Integer> positions = new ArrayList<>(sections.keySet());
        List<String> values = new ArrayList<>(sections.values());
        values.add(positions.indexOf(to), values.remove(positions.indexOf(from)));
        for (int i = 0; i < positions.size(); i++) {
            sections.put(positions.get(i), values.get(i));
        }
        return to;
    }

    /**
     * <p>Scans settings to detect move button actions and sets the _action field accordingly.
     */
    public void setMovingAction() {
        for (Object o : _settings.keySet()) {
            if (!(o instanceof String)) {continue;}
            String k = (String) o;
            if (k.startsWith(MOVE_PREFIX) && k.endsWith(".x") && _settings.get(k) != null) {
                _action = k.substring(0, k.length() - 2);
                break;
            }
        }
    }

}
