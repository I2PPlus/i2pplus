package org.mindrot.jbcrypt;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * <p>The cost field of a bcrypt hash, and the bound that keeps it honest.
 * <p>
 * CVE-2015-0886 is an integer overflow in jBCrypt before 0.4: the round count
 * is {@code 1 << log_rounds}, so a cost of 31 or more shifts into negative
 * territory and the key-stretching loop runs a number of rounds that has
 * nothing to do with the cost the hash advertises - a hash that reads as
 * expensive is stretched by far less, which is what made brute force against
 * the maximum exponent easier. This tree's vendored {@code BCrypt} is at the
 * 0.4 source level and rejects the cost before it shifts; the tag in the file
 * used to say 0.2, which is why every component scan re-reported the CVE.
 * These cases pin the guard itself, so a re-vendor cannot quietly drop it.
 *
 * @since 0.9.72+
 */
public class BCryptCostTest {

    /**
     * <p>A 22-character salt body - the bcrypt base64 encoding of 16 salt bytes,
     * and one that survives decode/encode unchanged, so the hash comes back
     * with the same body it was given.
     */
    private static final String SALT = "If6bvum7DFjUnE9p2uDeDu";

    /** <p>Runs the cost cases; it holds no state. */
    public BCryptCostTest() {}

    /**
     * <p>Builds a hash prefix for a cost, e.g. {@code $2a$31$} plus the salt body.
     *
     * @param cost the two-digit cost field to put in the hash
     * @return a full bcrypt string to hand to {@code hashpw}
     */
    private static String hashWithCost(String cost) {
        return "$2a$" + cost + '$' + SALT;
    }

    /**
     * <p>The CVE case: a cost of 31 is the first value whose shift overflows, and
     * it is refused before any work is done.
     */
    @Test
    public void costJustPastTheBoundIsRefused() {
        try {
            BCrypt.hashpw("password", hashWithCost("31"));
            fail("a cost of 31 must not be hashed");
        } catch (IllegalArgumentException iae) {
            assertEquals("Bad number of rounds", iae.getMessage());
        }
    }

    /** <p>A cost far past the bound is refused by the same guard, not by luck. */
    @Test
    public void costFarPastTheBoundIsRefused() {
        try {
            BCrypt.hashpw("password", hashWithCost("99"));
            fail("a cost of 99 must not be hashed");
        } catch (IllegalArgumentException iae) {
            assertEquals("Bad number of rounds", iae.getMessage());
        }
    }

    /** <p>The lower bound is part of the same contract - a 3 is refused too. */
    @Test
    public void costBelowTheBoundIsRefused() {
        try {
            BCrypt.hashpw("password", hashWithCost("03"));
            fail("a cost of 3 must not be hashed");
        } catch (IllegalArgumentException iae) {
            assertEquals("Bad number of rounds", iae.getMessage());
        }
    }

    /**
     * <p>A cost inside the range still hashes, still verifies, and echoes the cost
     * it was hashed with - the guard must not break the normal path.
     */
    @Test
    public void costInsideTheBoundStillHashesAndVerifies() {
        String hash = BCrypt.hashpw("password", hashWithCost("04"));
        assertTrue(hash.startsWith("$2a$04$" + SALT));
        assertTrue(BCrypt.checkpw("password", hash));
        assertFalse(BCrypt.checkpw("passwordx", hash));
    }

    /**
     * <p>{@code gensalt()} refuses a cost above 30 but still emits one below 10,
     * so a small cost can be generated and only fails when it is used. That
     * asymmetry is upstream's; pinning it here means a re-vendor that changes
     * either half shows up as a failing case rather than a silent one.
     */
    @Test
    public void gensaltRefusesTheTopOfTheRangeOnly() {
        try {
            BCrypt.gensalt(31);
            fail("gensalt(31) must be refused");
        } catch (IllegalArgumentException iae) {
            assertTrue(iae.getMessage().contains("30"));
        }
        String small = BCrypt.gensalt(3);
        assertTrue(small.startsWith("$2a$03$"));
        try {
            BCrypt.hashpw("password", small);
            fail("a generated cost of 3 must still be refused at hash time");
        } catch (IllegalArgumentException iae) {
            assertEquals("Bad number of rounds", iae.getMessage());
        }
    }
}
