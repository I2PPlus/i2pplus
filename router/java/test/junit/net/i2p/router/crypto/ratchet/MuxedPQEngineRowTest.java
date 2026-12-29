package net.i2p.router.crypto.ratchet;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>Pins the two rows the hybrid engine writes when its post-quantum stage does
 * not produce a session, and which of the two a given message size selects.
 * <p>The rows are the only operator-visible trace of that stage, and the pair of
 * throttle keys is what keeps a flood of one condition from hiding the other, so
 * the wording and the split are the contract under test.
 */
public class MuxedPQEngineRowTest {

    /** <p>ML-KEM-768 new-session minimum, 1184 + 112 + 7 = 1303 bytes. */
    private static final int MIN768 = ECIESAEADEngine.MIN_NS_MLKEM768_SIZE;

    /**
     * <p>Runs the cases. The row builder is a static taking the size and the branch
     * as arguments, so no engine or key is needed.
     */
    public MuxedPQEngineRowTest() {
    }

    /**
     * <p>A message below the PQ minimum is reported as skipped, not as a failed
     * decrypt: the engine never touched the crypto, and the old row claimed a
     * size check that runs before the tag lookups when in fact both lookups and
     * the ratchet attempt have already run.
     */
    @Test
    public void theTooSmallRowNamesTheSkipNotAFailedDecrypt() {
        String row = MuxedPQEngine.pqNewSessionRow(true, 752, MIN768);
        assertTrue(row, row.startsWith("PQ new session stage skipped -> "));
        assertFalse(row, row.contains("tag attempt"));
        assertFalse(row, row.contains("No tag matched"));
    }

    /**
     * <p>Both sizes are printed with their units, because the reader is comparing
     * the row against a wire-format constant and a bare number cannot be compared.
     */
    @Test
    public void theTooSmallRowCarriesBothSizesWithUnits() {
        String row = MuxedPQEngine.pqNewSessionRow(true, 752, MIN768);
        assertTrue(row, row.contains("Received: 752 bytes"));
        assertTrue(row, row.contains("Minimum: " + MIN768 + " bytes"));
    }

    /**
     * <p>A message at or above the minimum was decrypted, so the row keeps the
     * greppable finding the operators already search for - and says it once, as one
     * clause. The old wording joined two fragments with a comma: "No tag matched,
     * after every attempt".
     */
    @Test
    public void theAttemptedRowKeepsTheNoTagFinding() {
        String row = MuxedPQEngine.pqNewSessionRow(false, MIN768, MIN768);
        assertTrue(row, row.startsWith("PQ new session decryption failed -> No tag matched"));
        assertFalse("no comma-joined fragments: " + row, row.contains(","));
    }

    /**
     * <p>The size that was attempted goes on the failure row. It is the one
     * measurement that separates a message too short to hold the encapsulation key
     * from one that held it and matched no key we hold, and without it the reader
     * cannot tell which failure the row reports.
     */
    @Test
    public void theAttemptedRowCarriesTheSizeItAttempted() {
        String row = MuxedPQEngine.pqNewSessionRow(false, 1400, MIN768);
        assertTrue(row, row.contains(" * Received: 1400 bytes"));
        assertFalse("the minimum is a constant of the key type: " + row,
                    row.contains("Minimum:"));
    }

    /**
     * <p>Neither row wraps, and neither runs past the log line limit: the
     * too-small row used to spend a continuation line on one pair of values,
     * which is a wrapping defect when the pair fits.
     */
    @Test
    public void neitherRowWrapsOrOverrunsTheLine() {
        for (String row : new String[] {MuxedPQEngine.pqNewSessionRow(true, 752, MIN768),
                                        MuxedPQEngine.pqNewSessionRow(false, MIN768, MIN768)}) {
            assertFalse(row, row.contains("\n"));
            assertTrue(row.length() + " chars: " + row, row.length() <= 100);
        }
    }
}
