package net.i2p.router.tunnel.pool;

import java.util.LinkedHashSet;
import java.util.Set;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * <p>The row and the counter for the build slots a dispatch pass spends without
 * configuring a tunnel for them.
 * <p>A pass is rationed by several ceilings, and the two counters that have always
 * existed - {@code tunnel.buildPassSlots} and {@code tunnel.buildPassStarted} - leave
 * a gap that could only be read as rationing. Measured on a live router on 2026-12-23
 * the pass was allowed 12.88 slots and started 6.56 builds, and the 6.32 in between was
 * not rationing at all: it was entries whose {@code configureNewTunnel()} returned null.
 * This test pins the row that names them and the counter that makes the gap readable
 * without subtraction.
 *
 * @since 0.9.72+
 */
public class BuildExecutorPassSlotTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class holds no per-test state, only the values the row is built from.
     */
    public BuildExecutorPassSlotTest() {}

    /** <p>Entries a live pass charged a slot for without configuring a tunnel. */
    private static final int NO_CONFIG = 6;

    /** <p>The slot allowance a live pass carried - the census figure, rounded. */
    private static final int SLOTS = 13;

    /** <p>Builds that live pass dispatched. */
    private static final int STARTED = 7;

    // ---------- the counter ----------

    /**
     * <p>The counter shares the pass-stat prefix so it sits beside the two it completes,
     * and its name says what it counts rather than a duration. The tree has already been
     * misled once by a stat whose name read as a unit: the console exporter read
     * "Timeout" in {@code tunnel.buildTimeout*} as seconds and served event counts on a
     * time axis.
     */
    @Test
    public void testStatNameCountsEntriesAndNotTime() {
        assertTrue(BuildExecutor.STAT_PASS_NO_CONFIG.startsWith("tunnel.buildPass"));
        String name = BuildExecutor.STAT_PASS_NO_CONFIG.toLowerCase();
        for (String unit : new String[] {"time", "ms", "second", "timeout"}) {
            assertFalse("the name reads as a unit: " + unit, name.contains(unit));
        }
        assertNotEquals(BuildExecutor.STAT_PASS_NO_CONFIG, BuildExecutor.STAT_PASS_SLOTS);
        assertNotEquals(BuildExecutor.STAT_PASS_NO_CONFIG, BuildExecutor.STAT_PASS_STARTED);
    }

    // ---------- the row ----------

    /**
     * <p>All three values are on the row. The entry count alone cannot be acted on:
     * six entries against a three-slot allowance is rationing, six against a full
     * allowance is pools that could not be configured, and only the pair of numbers
     * beside it tells them apart.
     */
    @Test
    public void testRowCarriesAllThreeValues() {
        String line = BuildExecutor.passSlotLine(NO_CONFIG, SLOTS, STARTED);
        assertTrue(line, line.contains("Entries: " + NO_CONFIG));
        assertTrue(line, line.contains("Slots allowed: " + SLOTS));
        assertTrue(line, line.contains("Builds: " + STARTED));
    }

    /**
     * <p>The house spine: the subject, then the arrow, then the measurements. A row that
     * lists values and then points an arrow at something, or ends on a dangling arrow,
     * reports nothing.
     */
    @Test
    public void testRowFollowsTheArrowSpine() {
        String line = BuildExecutor.passSlotLine(NO_CONFIG, SLOTS, STARTED);
        int arrow = line.indexOf(" -> ");
        assertTrue(line, arrow > 0);
        assertEquals("one arrow per row", line.indexOf("->"), line.lastIndexOf("->"));
        assertTrue("the arrow must point at words on the same line",
                   arrow < line.length() - "->".length() - 1);
        assertTrue("the subject leads", !line.startsWith("["));
    }

    /**
     * <p>House key style: {@code key: value}, never {@code key=value}, and every segment
     * is a distinct key at the same level. A repeated key makes a tally unreadable and a
     * bare number names no object.
     */
    @Test
    public void testRowUsesHouseKeyStyle() {
        String line = BuildExecutor.passSlotLine(NO_CONFIG, SLOTS, STARTED);
        assertFalse(line, line.contains("="));
        String[] segments = line.split(" -> ")[1].split(" \\* ");
        Set<String> keys = new LinkedHashSet<>();
        for (String segment : segments) {
            String key = segment.split(":")[0];
            assertTrue("segment without a key: " + segment, segment.contains(": "));
            assertTrue("duplicate key: " + key, keys.add(key));
            assertEquals("key not in prose form: " + key, key, key.substring(0, 1)
                                                                            .toUpperCase() +
                         key.substring(1));
        }
        assertTrue("no measured value carries a count of objects", keys.size() >= 3);
    }

    /**
     * <p>The emitted line stays inside the log-line limit, and the row is one line - it
     * is written once per dispatch pass, and passes run every couple of seconds.
     */
    @Test
    public void testRowFitsOneLine() {
        for (int[] vals : new int[][] {{1, 6, 0}, {NO_CONFIG, SLOTS, STARTED},
                                       {999, 9999, 9999}}) {
            String line = BuildExecutor.passSlotLine(vals[0], vals[1], vals[2]);
            for (String emitted : line.split("\n")) {
                assertTrue("over 100 (" + emitted.length() + "): " + emitted,
                           emitted.length() <= 100);
            }
            assertEquals("one line per pass", 1, line.split("\n").length);
        }
    }

    /**
     * <p>The row prints the values it is given, with no clamping and no segment dropped
     * for being zero. A pass that dispatched nothing while spending slots is the most
     * interesting case there is, and a row that quietly omitted the zero would hide it.
     */
    @Test
    public void testZeroValuesAreStillPrinted() {
        String line = BuildExecutor.passSlotLine(1, 3, 0);
        assertTrue(line, line.contains("Entries: 1"));
        assertTrue(line, line.contains("Slots allowed: 3"));
        assertTrue(line, line.contains("Builds: 0"));
    }
}
