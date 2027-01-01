package net.i2p.router.web.helpers;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.StringTokenizer;
import java.util.TreeMap;
import net.i2p.router.web.GraphGenerator;
import net.i2p.router.web.HelperBase;
import net.i2p.stat.FrequencyStat;
import net.i2p.stat.Rate;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;
import net.i2p.util.Log;

/**
 * <p>Helper for statistics configuration page rendering and form processing.
 * @since 0.9.33
 */
public class ConfigStatsHelper extends HelperBase {
    /** <p>Logger for this class. */
    private Log _log;
    /** <p>Names of the stats that have graphs. */
    private final Set<String> _graphs;
    /** <p>List of names of stats which are remaining, ordered by nested groups. */
    private final List<String> _stats;
    /** <p>Name of the stat being shown. */
    private String _currentStatName;
    /** <p>Graph file name for the stat being shown. */
    private String _currentGraphName;
    /** <p>Description shown for the stat being shown. */
    private String _currentStatDescription;
    /** <p>Group the stat being shown belongs to. */
    private String _currentGroup;
    /** <p>True if the current stat is the first in the group. */
    private boolean _currentIsFirstInGroup;
    /** <p>True if the stat being shown is currently graphed. */
    private boolean _currentIsGraphed;
    /** <p>True if the stat being shown could be graphed. */
    private boolean _currentCanBeGraphed;

    /**
     * <p>Construct a new ConfigStatsHelper.
     */
    public ConfigStatsHelper() {
        _stats = new ArrayList<>();
        _graphs = new HashSet<>();
    }

    /**
     * <p>Configure this bean to query a particular router context.
     *
     * @param contextId beginning few characters of the routerHash, or null to pick
     * the first one we come across.
     */
    @Override
    public void setContextId(String contextId) {
        super.setContextId(contextId);
        _log = _context.logManager().getLog(ConfigStatsHelper.class);

        Map<String, SortedSet<String>> unsorted = _context.statManager().getStatsByGroup();
        Map<String, Set<String>> groups = new TreeMap<>(new AlphaComparator());
        groups.putAll(unsorted);
        for (Set<String> stats : groups.values()) {
             _stats.addAll(stats);
        }

        // create a local copy of the config. Querying r.getSummaryListener()
        // lags behind, as GraphGenerator only runs once a minute.
        String specs = _context.getProperty("stat.summaries", GraphGenerator.DEFAULT_DATABASES);
        StringTokenizer tok = new StringTokenizer(specs, ",");
        while (tok.hasMoreTokens()) {
            _graphs.add(tok.nextToken().trim());
        }
    }

    /**
     * <p>Move the cursor to the next known stat, returning true if a valid
     * stat is available.
     *
     * @return true if a valid stat is available, otherwise false
     */
    public boolean hasMoreStats() {
        if (_stats.isEmpty())
            return false;
        _currentIsGraphed = false;
        _currentStatName = _stats.remove(0);
        RateStat rs = _context.statManager().getRate(_currentStatName);
        if (rs != null) {
            _currentStatDescription = rs.getDescription();
            if (_currentGroup == null)
                _currentIsFirstInGroup = true;
            else if (!rs.getGroupName().equals(_currentGroup))
                _currentIsFirstInGroup = true;
            else
                _currentIsFirstInGroup = false;
            _currentGroup = rs.getGroupName();
            long period = rs.getPeriods()[0]; // should be the minimum
            if (period <= 10*60*1000) {
                Rate r = rs.getRate(period);
                _currentCanBeGraphed = r != null;
                if (_currentCanBeGraphed) {
                    // see above
                    //_currentIsGraphed = r.getSummaryListener() != null;
                    _currentGraphName = _currentStatName + "." + period;
                    _currentIsGraphed = _graphs.contains(_currentGraphName);
                }
            } else {
                _currentCanBeGraphed = false;
            }
        } else {
            FrequencyStat fs = _context.statManager().getFrequency(_currentStatName);
            if (fs != null) {
                _currentStatDescription = fs.getDescription();
                if (_currentGroup == null)
                    _currentIsFirstInGroup = true;
                else if (!fs.getGroupName().equals(_currentGroup))
                    _currentIsFirstInGroup = true;
                else
                    _currentIsFirstInGroup = false;
                _currentGroup = fs.getGroupName();
                _currentCanBeGraphed = false;
            } else {
                if (_log.shouldError())
                    _log.error("Stat does not exist -> Nothing to display" +
                           " * Stat: " + _currentStatName);
                return false;
            }
        }
        return true;
    }

    /**
     * <p>Is the current stat the first in the group?
     *
     * @return true if the current stat is the first in the group
     */
    public boolean groupRequired() {
        if (_currentIsFirstInGroup) {
            _currentIsFirstInGroup = false;
            return true;
        } else {
            return false;
        }
    }
    /**
     * <p>What group is the current stat in.
     *
     * @return the current group name
     */
    public String getCurrentGroupName() { return _currentGroup; }
    /**
     * <p>Get the current stat name.
     *
     * @return the stat name as entered, or null
     */
    public String getCurrentStatName() { return _currentStatName; }
    /**
     * <p>Get the display label for the current stat.
     *
     * @return the label shown beside the checkbox
     * @since 0.9.71+
     */
    public String getCurrentStatLabel() { return statLabel(_currentStatName); }
    /**
     * <p>The id attribute for the current group's row, in the form the stats pages
     * use to pair a label with the control it labels.
     *
     * @return the id for {@link #getCurrentGroupName()}, escaped for an attribute
     * @since 0.9.72+
     */
    public String getCurrentGroupId() { return StatsGenerator.elementId(_currentGroup); }
    /**
     * <p>The id attribute for the current stat's checkbox, and the value its
     * label's for attribute has to carry to reach it.
     *
     * @return the id for {@link #getCurrentStatName()}, escaped for an attribute
     * @since 0.9.72+
     */
    public String getCurrentStatId() { return StatsGenerator.elementId(_currentStatName); }
    /**
     * <p>The short name shown beside a stat's checkbox on the configstats page.
     * <p>An ordinary stat name is a dotted subsystem path such as
     * {@code tunnel.buildTimeout}, and the subsystem is dropped because the section
     * header already states it. A pool's rates are named for the tunnel instead:
     * {@code [harry.i2p] InBps}. The first dot there sits inside the name, and cutting
     * at it turned four different services into four identical "i2p] InBps" labels.
     * A prefix carrying a bracket or a space is therefore a name rather than a
     * subsystem, and is shown whole.
     *
     * @param statName the stat name, or null
     * @return the display label, never null; null yields the empty string
     * @since 0.9.71+
     */
    static String statLabel(String statName) {
        if (statName == null) {
            return "";
        }
        int dot = statName.indexOf('.');
        if (dot > 0) {
            String prefix = statName.substring(0, dot);
            if (prefix.indexOf('[') >= 0 || prefix.indexOf(' ') >= 0) {
                return statName;
            }
            statName = statName.substring(dot + 1);
        }
        return abbreviate(statName);
    }

    /**
     * <p>Shorten a stat name to what fits beside its checkbox.
     * <p>The rules are ordered rather than alphabetical: {@code receive} rewrites to
     * {@code RX}, which the later {@code RXBps} rule expands again to {@code ReceiveBps},
     * so the chain may not be reordered. Every rule names a stat actually seen on the
     * page. The dotted rules only ever see a name whose subsystem prefix was dropped, a
     * pool name with a dot in it having been returned whole by {@link #statLabel}.
     *
     * @param label a stat name, with any subsystem prefix already removed
     * @return the abbreviated label, never null
     */
    private static String abbreviate(String label) {
        return label.replace("participating", "part").replace("Exploratory", "Expl")
                    .replace("Received", "RX")
                    .replace("con.", "").replace("garlic.decryptFail", "garlic.DecryptFail")
                    .replace(".data", ".Data").replace(".drop", ".Drop").replace(".delay", ".Delay")
                    .replace(".new", ".New").replace(".in", ".In").replace(".out", ".Out")
                    .replace("receive", "RX").replace("RXBps", "ReceiveBps")
                    .replace(".full", ".Full").replace(".size", ".Size").replace(".dups", ".Dups");
    }
    /**
     * <p>Get the current graph name.
     *
     * @return the graph name as entered, or null
     */
    public String getCurrentGraphName() { return _currentGraphName; }
    /**
     * <p>Get the description of the current stat.
     *
     * @return the current stat description
     */
    public String getCurrentStatDescription() { return _currentStatDescription; }
    /**
     * <p>Check whether the current stat is graphed.
     *
     * @return true if the current stat is graphed
     */
    public boolean getCurrentIsGraphed() { return _currentIsGraphed; }
    /**
     * <p>Check whether the current stat can be graphed.
     *
     * @return true if the current stat can be graphed
     */
    public boolean getCurrentCanBeGraphed() { return _currentCanBeGraphed; }
    /**
     * <p>Check whether the full stats are enabled.
     *
     * @return true if full stats are enabled
     */
    public boolean getIsFull() { return _context.getBooleanProperty(StatManager.PROP_STAT_FULL); }

    /**
     * <p>Translated sort
     * Inner class, can't be Serializable.
     * @since 0.9.4
     */
    private class AlphaComparator implements Comparator<String> {
        /** <p>Orders stat names alphabetically. */
        private AlphaComparator() {}
        @Override
        public int compare(String lhs, String rhs) {
            // compare raw keys, not translated
            boolean lrouter = lhs.startsWith("Router");
            boolean rrouter = rhs.startsWith("Router");
            if (lrouter && !rrouter) {return -1;}
            if (rrouter && !lrouter) {return 1;}

            String lname = _t(lhs);
            String rname = _t(rhs);
            return Collator.getInstance().compare(lname, rname);
        }
    }
}
