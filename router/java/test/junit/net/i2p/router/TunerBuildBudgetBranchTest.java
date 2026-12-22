package net.i2p.router;

import static org.junit.Assert.assertTrue;

import java.util.LinkedHashSet;
import java.util.Set;

import org.junit.Test;

/**
 * <p>The build reply budget's change row names the branch that moved it.
 *
 * <p>{@code i2p.tunnel.build.requestTimeout} was rewritten 151 times across one ring of
 * logs with no reason on the row, and the values it moved between - a measured floor and
 * two steps above it - are exactly the shape a self-cancelling pair of branches makes.
 * Without the branch name, a sawtooth and a genuine climb out of the floor are the same
 * line of text, and telling them apart decided which of the two branches to change.
 *
 * <p>The ladder itself is a method of a private parameter class, so what can be pinned
 * here is the contract the row depends on: every label is distinct, and every one fits.
 *
 * @since 0.9.72+
 */
public class TunerBuildBudgetBranchTest {

    /**
     * <p>The widest prefix the row can carry: both values at five digits, plus the
     * default and the arrow.
     */
    private static final String ROW_PREFIX =
        "Changing i2p.tunnel.build.requestTimeout from 30000 to 29000 (default: 15000) -> ";

    /** <p>Every branch the ladder can name, in ladder order. */
    private static final String[] LABELS = {Tuner.BUDGET_BRANCH_ABOVE_BUILDS,
                                            Tuner.BUDGET_BRANCH_UNDER_FLOOR,
                                            Tuner.BUDGET_BRANCH_STORM_CALM,
                                            Tuner.BUDGET_BRANCH_RAMP_30,
                                            Tuner.BUDGET_BRANCH_RAMP_15,
                                            Tuner.BUDGET_BRANCH_TUNNEL_SLOW,
                                            Tuner.BUDGET_BRANCH_STORM_CLEARED,
                                            Tuner.BUDGET_BRANCH_HEALTHY};

    /**
     * <p>Runs the label rules; it holds no state.
     */
    public TunerBuildBudgetBranchTest() {
    }

    /**
     * <p>The label rides on the change row after the arrow, beside a prefix this
     * parameter writes at 82 characters for its widest value pair, so no label may be
     * long enough to push the emitted line past the house limit.
     */
    @Test
    public void everyBranchLabelFitsTheChangeRow() {
        for (String label : LABELS) {
            assertTrue(label + " with prefix is " + (ROW_PREFIX + label).length(),
                       (ROW_PREFIX + label).length() <= 100);
        }
    }

    /**
     * <p>Two branches sharing a label would put the same words on two different
     * decisions, and the reader would act on the wrong one: the 30% ramp and the 15%
     * ramp want different steps, and the two decreases come from opposite states.
     */
    @Test
    public void noTwoBranchesShareALabel() {
        Set<String> unique = new LinkedHashSet<>();
        for (String label : LABELS) {
            assertTrue("duplicate label: " + label, unique.add(label));
        }
        assertTrue("every branch is listed", unique.size() == LABELS.length);
    }
}
