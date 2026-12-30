package net.i2p.router.crypto.ratchet;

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
 * <p>Pins the ECIES/AEAD decrypt counters on the stats page. The pair of
 * success counters was dropped from the engine's constructor once and nothing
 * failed: {@code updateFrequency()} drops the update for a name nobody created,
 * so the failure count went on reporting while the two counters that give it
 * meaning disappeared. 242,385 failed PQ new-session decrypts in 6h22m sat beside
 * a failure count with no success count to read against it.
 *
 * @since 0.9.72+
 */
public class ECIESDecryptStatRegistrationTest {

    /**
     * <p>Runs the cases. The registration helper is static and takes the stat
     * manager, so no router context or key material is needed.
     */
    public ECIESDecryptStatRegistrationTest() {
    }

    /**
     * <p>A new session established by decryption is counted, so a flood of failed
     * new sessions can be read against the sessions that did get established.
     */
    @Test
    public void theNewSessionCounterIsRegistered() {
        StatManager sm = mock(StatManager.class);
        ECIESAEADEngine.createDecryptStats(sm);
        verify(sm).createRequiredFrequencyStat(eq("crypto.eciesAEAD.decryptNewSession"), anyString(),
                                               eq("Encryption"), any(long[].class));
    }

    /**
     * <p>A decrypt against an established session's tag is counted, the other half
     * of the ratio that says whether decrypt failures are junk or churn.
     */
    @Test
    public void theExistingSessionCounterIsRegistered() {
        StatManager sm = mock(StatManager.class);
        ECIESAEADEngine.createDecryptStats(sm);
        verify(sm).createRequiredFrequencyStat(eq("crypto.eciesAEAD.decryptExistingSession"), anyString(),
                                               eq("Encryption"), any(long[].class));
    }

    /**
     * <p>The failure counter keeps the name the graphs and the stats page already
     * use - renaming it silently loses its history.
     */
    @Test
    public void theFailureCounterKeepsItsName() {
        StatManager sm = mock(StatManager.class);
        ECIESAEADEngine.createDecryptStats(sm);
        verify(sm).createRequiredFrequencyStat(eq("crypto.eciesAEAD.decryptFailed"), anyString(),
                                               eq("Encryption"), any(long[].class));
    }

    /**
     * <p>The post-quantum half of the decrypt failures is counted on its own, so a
     * peer that has not adopted the PQ key types shows up as its own row instead of
     * as unexplained load on the total - 242,385 of them in 6h22m on one router.
     */
    @Test
    public void thePQFailureCounterIsRegistered() {
        StatManager sm = mock(StatManager.class);
        ECIESAEADEngine.createDecryptStats(sm);
        verify(sm).createRequiredFrequencyStat(eq("crypto.eciesAEAD.pqDecryptFailed"), anyString(),
                                               eq("Encryption"), any(long[].class));
    }

    /**
     * <p>A PQ new-session attempt that was skipped for being below the type's
     * minimum is counted apart from the attempts that ran and failed, so the PQ
     * failure total says how many decrypts actually happened.
     */
    @Test
    public void thePQTooSmallCounterIsRegistered() {
        StatManager sm = mock(StatManager.class);
        ECIESAEADEngine.createDecryptStats(sm);
        verify(sm).createRequiredFrequencyStat(eq("crypto.eciesAEAD.pqNewSessionTooSmall"), anyString(),
                                               eq("Encryption"), any(long[].class));
    }

    /**
     * <p>A post-quantum garlic message that reached us with no session tags at all is
     * counted where it ends, at the garlic parser. The parser's row is throttled a
     * thousand to one, so the log cannot carry the population: 385,982 of these in 159
     * minutes on a live router wrote 396 rows, and the new-session PQ counters above held
     * 1,092 for the whole boot.
     */
    @Test
    public void thePQGarlicNoTagsCounterIsRegistered() {
        StatManager sm = mock(StatManager.class);
        ECIESAEADEngine.createDecryptStats(sm);
        verify(sm).createRequiredFrequencyStat(eq("crypto.eciesAEAD.pqGarlicNoTags"), anyString(),
                                               eq("Encryption"), any(long[].class));
    }

    /**
     * <p>Tags in hand and no match is a different failure from no tags at all, and is
     * counted apart from it: one is a destination we have no session with, the other a
     * session that has fallen out of step.
     */
    @Test
    public void thePQGarlicNoMatchCounterIsRegistered() {
        StatManager sm = mock(StatManager.class);
        ECIESAEADEngine.createDecryptStats(sm);
        verify(sm).createRequiredFrequencyStat(eq("crypto.eciesAEAD.pqGarlicNoMatch"), anyString(),
                                               eq("Encryption"), any(long[].class));
    }

    /**
     * <p>Every counter carries a description an operator can read, and short enough
     * to survive a graph label: the stats page and the graph images both render it,
     * and a long one comes back truncated to an unreadable prefix.
     */
    @Test
    public void everyCounterCarriesAShortDescription() {
        StatManager sm = mock(StatManager.class);
        ECIESAEADEngine.createDecryptStats(sm);
        ArgumentCaptor<String> names = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> descriptions = ArgumentCaptor.forClass(String.class);
        verify(sm, times(7)).createRequiredFrequencyStat(names.capture(),
                                                         descriptions.capture(),
                                                         eq("Encryption"), any(long[].class));
        for (int i = 0; i < 7; i++) {
            String name = names.getAllValues().get(i);
            String desc = descriptions.getAllValues().get(i);
            assertTrue(name + " has no description", desc.length() > 10);
            assertTrue(name + " description is " + desc.length() + " chars", desc.length() <= 45);
        }
    }
}
