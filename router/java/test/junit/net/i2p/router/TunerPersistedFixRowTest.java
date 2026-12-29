package net.i2p.router;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>The row for a value the Tuner found in its store out of range and corrected on
 * the way in.
 * <p>A live boot wrote two rows for one stored value: {@code Healed persisted value
 * 308 up to default 384 for ntcp.sendPool.capacity} and {@code Clamped persisted value
 * 308 to 384 for ntcp.sendPool.capacity (range 384-12288)}. Same parameter, same
 * before, same after - and a reader who saw both counted two defects in the store when
 * there was one value sitting below both the shipped default and the range floor.
 *
 * @since 0.9.72+
 */
public class TunerPersistedFixRowTest {

    /**
     * <p>Runs the cases. The row builder is a static taking the values as arguments,
     * so no Tuner, autotune config or context is needed.
     */
    public TunerPersistedFixRowTest() {
    }

    /**
     * <p>The measured boot event: one row, the parameter named once, and the reason
     * says which two bounds the value sat below.
     */
    @Test
    public void oneRowNamesOneCorrectedValue() {
        String row = Tuner.BaseParam.persistedFixRow("ntcp.sendPool.capacity", 308, 384, 384,
                                                     384, 12288, true);
        assertEquals("the parameter is named once: " + row, 1,
                     row.split("ntcp.sendPool.capacity").length - 1);
        assertTrue(row, row.startsWith("Corrected ntcp.sendPool.capacity's stored value -> "));
        assertTrue("both bounds the value missed: " + row,
                   row.contains("Below its default"));
        assertTrue("the before and after values: " + row,
                   row.contains("Was: 308 * Now: 384"));
        assertTrue(row, row.contains("Default: 384"));
        assertTrue(row, row.contains("Range: 384-12288"));
    }

    /**
     * <p>A value that only fell outside its range is not a heal, and the row says the
     * one reason it has - no default segment, because the default played no part.
     */
    @Test
    public void aClampAloneSaysOnlyTheRange() {
        String row = Tuner.BaseParam.persistedFixRow("netdb.searchLimit", 5000, 4000, 1000,
                                                     100, 4000, false);
        assertTrue(row, row.contains("-> Outside its range"));
        assertTrue(row, row.contains("Was: 5000 * Now: 4000"));
        assertFalse("the default had nothing to do with it: " + row, row.contains("Default:"));
    }

    /**
     * <p>No {@code for <param>} tail and no parenthesized range - the two forms the
     * pair of rows used, and neither is how a row names its subject or its values.
     */
    @Test
    public void noTailAndNoParenthetical() {
        String row = Tuner.BaseParam.persistedFixRow("udp.peer.minRTO", 1, 100, 100,
                                                     100, 60000, true);
        assertFalse(row, row.contains(" for udp.peer.minRTO"));
        assertFalse(row, row.contains("("));
        assertFalse(row, row.contains(")"));
    }

    /**
     * <p>Every line the row renders stays inside the log page, whatever the parameter
     * name - the values break between segments when they will not share the line.
     */
    @Test
    public void everyLineFitsThePage() {
        String row = Tuner.BaseParam.persistedFixRow(
                "i2p.tunnel.requestThrottle.sustainedModerateLoadMs", 1, 100, 100,
                100, 600000, true);
        for (String line : row.split("\n")) {
            assertTrue(line.length() + " chars: " + line, line.length() <= 100);
        }
        assertTrue("the values survive the break: " + row, row.contains("Range: 100-600000"));
    }
}
