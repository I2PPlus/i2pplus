package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.Test;

import net.i2p.data.DataHelper;

/**
 * <p>The reason a floodfill drops a lookup for arriving too often.
 * <p>The words name the caps the lookup was actually measured against, so the row can be checked
 * against the tuning page. They also used to be built - two duration formats and six
 * concatenations - for every lookup that reached the handler, at every log level, on a
 * packet-handler thread, whether or not the lookup was dropped and whether or not anything was
 * going to be logged. Written beside the finding they also put the row past the log page: the
 * longest head this row writes is 70 characters.
 *
 * @since 0.9.72+
 */
public class FloodfillLookupRateRowTest {

    /**
     * <p>A fixture group for the dropped-lookup reason; it holds no state.
     *
     * @since 0.9.72+
     */
    public FloodfillLookupRateRowTest() {}

    /**
     * <p>With a throttler, both caps are printed as the numbers they are and both windows carry
     * the unit the duration formatter supplies, under keys that say what each one counts.
     */
    @Test
    public void theReasonNamesBothCapsAndBothWindows() {
        LookupThrottler throttler = mock(LookupThrottler.class);
        when(throttler.getMaxLookups()).thenReturn(100);
        when(throttler.getCleanTimeMs()).thenReturn(60 * 60 * 1000L);
        String reason = FloodfillDatabaseLookupMessageHandler.rateReason(throttler);
        assertEquals(" -> Over the lookup rate" +
                     "\n* Limit: 100 lookups in 60m * Burst: " +
                     LookupThrottler.getBurstThreshold() + " in " +
                     DataHelper.formatDuration(LookupThrottler.getBurstWindowMs()), reason);
        assertTrue(reason, reason.startsWith(" -> "));
    }

    /**
     * <p>With no throttler there are no caps to name, and the row says the plain thing rather
     * than printing a zero where a number belongs.
     */
    @Test
    public void noThrottlerStillGivesAReason() {
        assertEquals(" -> Over the lookup rate",
                     FloodfillDatabaseLookupMessageHandler.rateReason(null));
    }

    /**
     * <p>The whole row - the longest head this finding writes, a direct LeaseSet lookup from a
     * floodfill, plus the caps - fits the log page on two lines, the finding on the first and
     * both caps on the second.
     */
    @Test
    public void theRowFitsThePageOnTwoLines() {
        LookupThrottler throttler = mock(LookupThrottler.class);
        when(throttler.getMaxLookups()).thenReturn(1000);
        when(throttler.getCleanTimeMs()).thenReturn(24 * 60 * 60 * 1000L);
        String row = "Dropping direct LeaseSet lookup from floodfill [wMroU3] for [abcdefgh]" +
                     FloodfillDatabaseLookupMessageHandler.rateReason(throttler);
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        for (String line : lines) {
            assertTrue(line + " is " + line.length() + " chars", line.length() <= 100);
        }
        assertTrue(row, row.contains("Limit: 1000 lookups in 24h"));
    }
}
