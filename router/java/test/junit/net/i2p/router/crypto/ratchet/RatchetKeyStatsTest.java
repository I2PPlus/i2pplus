package net.i2p.router.crypto.ratchet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import org.junit.Test;
import org.mockito.ArgumentCaptor;

import net.i2p.stat.StatManager;

/**
 * <p>The ratchet's key counters. The "Sending keys" record used to be the only
 * thing that reported a key rotation, and it ran once per message: 285 identical
 * records in a single instant on a router pushing a burst of messages to one
 * destination, 419 records in nine minutes across five tag sets. The record went
 * to debug, so the counter is what the stats page has to show instead - and a
 * counter that is never registered shows as a missing row, not as zero.
 *
 * @since 0.9.72+
 */
public class RatchetKeyStatsTest {

    /**
     * <p>Runs the cases. The registration helper is static and takes the stat
     * manager, so no router context or key manager is needed.
     */
    public RatchetKeyStatsTest() {
    }

    /**
     * <p>The rotation counter is registered as a required frequency stat, so it is
     * on the stats page at zero rather than missing.
     */
    @Test
    public void theRotationCounterIsRegistered() {
        StatManager sm = mock(StatManager.class);
        RatchetSKM.createKeyStats(sm);
        verify(sm).createFrequencyStat(eq(RatchetSKM.STAT_KEYS_SENT), anyString(), eq("Encryption"),
                                       any(long[].class));
    }

    /**
     * <p>The rejected-key counter keeps the name the graphs and the stats page
     * already use - renaming it silently loses its history.
     */
    @Test
    public void theRejectedKeyCounterKeepsItsName() {
        StatManager sm = mock(StatManager.class);
        RatchetSKM.createKeyStats(sm);
        verify(sm).createFrequencyStat(eq("crypto.ratchetKeyRejected"), anyString(), eq("Encryption"),
                                       any(long[].class));
    }

    /**
     * <p>Both names are the {@code crypto.} family the rest of the ratchet's stats
     * are in, and both are spelled out so a graph can be built against them.
     */
    @Test
    public void theStatNamesAreFixedStrings() {
        assertEquals("crypto.ratchetKeysSent", RatchetSKM.STAT_KEYS_SENT);
        assertEquals("crypto.ratchetKeyRejected", RatchetSKM.STAT_KEY_REJECTED);
    }

    /**
     * <p>Every counter registered here carries a description that says what is
     * being counted - the stats page shows the description, and a reader has no
     * source open to decode a bare name.
     */
    @Test
    public void everyCounterCarriesADescription() {
        StatManager sm = mock(StatManager.class);
        RatchetSKM.createKeyStats(sm);
        ArgumentCaptor<String> names = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> descriptions = ArgumentCaptor.forClass(String.class);
        verify(sm, times(2)).createFrequencyStat(names.capture(), descriptions.capture(), eq("Encryption"),
                                                 any(long[].class));
        assertEquals(2, names.getAllValues().size());
        for (int i = 0; i < 2; i++) {
            String desc = descriptions.getAllValues().get(i);
            assertTrue(names.getAllValues().get(i) + " -> " + desc, desc.length() > 30);
            assertFalse(desc, desc.toLowerCase().contains("stat"));
        }
    }
}
