package net.i2p.router.peermanager;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Pins the change-only rule for the peer test requeue row. The job requeues
 * every round and the delay is the same value round after round, so an
 * unconditional row printed some 1,200 identical lines in the first four hours
 * of a run.
 */
public class PeerTestDelayRowTest {

    @Test
    public void unchangedDelayReportsNothing() {
        assertNull(PeerTestJob.nextDelayRow(5 * 60 * 1000L, 5 * 60 * 1000L));
    }

    @Test
    public void firstRoundReports() {
        assertNotNull(PeerTestJob.nextDelayRow(5 * 60 * 1000L, -1));
    }

    @Test
    public void changedDelayReports() {
        String row = PeerTestJob.nextDelayRow(3 * 60 * 1000L, 5 * 60 * 1000L);
        assertNotNull(row);
        assertTrue(row, row.contains("3m"));
    }

    @Test
    public void rowCarriesTheFormattersUnit() {
        // formatDuration picks the unit: a raw ms value makes the reader divide
        // by 1000 to learn when the next round runs.
        String row = PeerTestJob.nextDelayRow(3000L, -1);
        assertTrue(row, row.contains("3s"));
        assertFalse(row, row.contains("3000"));
    }

    @Test
    public void rowFitsOneLine() {
        String row = PeerTestJob.nextDelayRow(5 * 60 * 1000L, -1);
        assertEquals(1, row.split("\n").length);
        assertTrue(row, row.length() < 80);
    }
}
