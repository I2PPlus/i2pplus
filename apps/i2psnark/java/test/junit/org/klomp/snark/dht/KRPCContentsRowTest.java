package org.klomp.snark.dht;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import net.i2p.util.Log;

import org.junit.Test;
import org.klomp.snark.bencode.BEValue;

/**
 * <p>Pins the row KRPC writes for a datagram it drops.
 *
 * <p>The datagram is whatever a peer chose to send - up to the 1400 bytes a UDP packet
 * holds - and the two rows that print it already say it was dropped. Rendering the whole
 * decoded structure made that row fourteen rows of the log page for one event, so the
 * contents are cut to one continuation line and marked.
 *
 * @since 0.9.72+
 */
public class KRPCContentsRowTest {

    /**
     * <p>Test instance; each test builds its own decoded datagram, so the instance
     * carries no state between them.
     */
    public KRPCContentsRowTest() {
    }

    /**
     * <p>House maximum for one emitted log line. Restated here because the
     * packer's own constant is package-private to core.
     */
    private static final int LINE_LIMIT = 100;

    /** <p>The finding these rows open with, as KRPC writes it.</p> */
    private static final String HEAD = "Received a datagram with no query waiting -> Dropping it";

    /** <p>A decoded datagram holding the given number of entries, the shape a peer sends.</p> */
    private static BEValue datagram(int entries) {
        List<BEValue> list = new ArrayList<BEValue>(entries);
        for (int i = 0; i < entries; i++) {
            list.add(new BEValue(new byte[0]));
        }
        return new BEValue(list);
    }

    /** <p>The budget comes from the packer, not from a hand-counted column.</p> */
    @Test
    public void theBudgetIsThePackerS() {
        assertEquals(Log.segmentBudget("Contents: "), KRPC.CONTENTS_LIMIT);
    }

    /** <p>A datagram that fits the line is shown in full, with no cut marker on it.</p> */
    @Test
    public void aShortDatagramIsShownInFull() {
        BEValue bev = datagram(4);
        String out = KRPC.contents(bev);
        assertEquals(bev.toString(), out);
        assertFalse(out.endsWith("..."));
    }

    /**
     * <p>A datagram past the budget is cut to the budget itself - the marker is inside
     * it, not extra - so the continuation line it feeds cannot go over the house maximum.
     */
    @Test
    public void aLongDatagramIsCutToTheBudget() {
        String out = KRPC.contents(datagram(40));
        assertEquals(KRPC.CONTENTS_LIMIT, out.length());
        assertTrue(out.endsWith("..."));
    }

    /**
     * <p>A datagram small enough for the finding's own line is shown there - the row
     * does not break after the head whatever the datagram holds.
     */
    @Test
    public void aSmallDatagramRidesTheFindingSLine() {
        String row = Log.packRow(HEAD, "Contents: " + KRPC.contents(datagram(1)));
        assertEquals(1, row.split("\n").length);
    }

    /**
     * <p>A datagram past the budget gets exactly one continuation line, and that line -
     * label and marker included - stays inside the house maximum.
     */
    @Test
    public void aLargeDatagramRidesOneMoreLine() {
        String row = Log.packRow(HEAD, "Contents: " + KRPC.contents(datagram(40)));
        String[] lines = row.split("\n");
        assertEquals(2, lines.length);
        assertTrue(lines[1].length() <= LINE_LIMIT);
    }
}
