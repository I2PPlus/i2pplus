package net.i2p.router.update;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import net.i2p.router.update.ConsoleUpdateManager.RegisteredChecker;
import net.i2p.update.Checker;
import net.i2p.update.UpdateMethod;
import net.i2p.update.UpdateTask;
import net.i2p.update.UpdateType;

import org.junit.Test;

/**
 * <p>Tests for the order the registered update checkers sort into.
 *
 * <p>The tie-break is a hash code, and a hash code spans the whole {@code int}
 * range, so the difference of two of them is not a valid comparison: at the
 * extremes {@code Integer.MAX_VALUE - Integer.MIN_VALUE} overflows to
 * {@code -1}, which tells a sorted collection the smaller of the two is the
 * larger. A comparator that reports the wrong sign mis-orders what it sorts and,
 * in a tree, can drop an element that was never equal to anything.
 *
 * @since 0.9.72+
 */
public class RegisteredCheckerOrderTest {

    /** <p>The type every registration in these cases is made for. */
    private static final UpdateType TYPE = UpdateType.ROUTER_SIGNED;

    /** <p>The method every registration in these cases is made for. */
    private static final UpdateMethod METHOD = UpdateMethod.HTTP;

    /** <p>Runs the cases; it holds no state. */
    public RegisteredCheckerOrderTest() {}

    /**
     * <p>A checker with a hash code of the test's choosing, so a pair of
     * registrations can be driven to the ends of the {@code int} range.
     */
    private static class FixedHashChecker implements Checker {

        /** <p>The value this checker's {@link #hashCode()} returns. */
        private final int _hash;

        /**
         * <p>A checker hashing to the given value.
         *
         * @param hash the hash code to report
         */
        FixedHashChecker(int hash) {
            _hash = hash;
        }

        /**
         * <p>Nothing to check - the order test never calls this.
         *
         * @param type the kind of update to look for
         * @param method the transport to fetch it over
         * @param id plugin name or ignored
         * @param currentVersion the running version
         * @param maxTime how long the check may take
         * @return null, always
         */
        @Override
        public UpdateTask check(UpdateType type, UpdateMethod method, String id,
                                String currentVersion, long maxTime) {
            return null;
        }

        /**
         * <p>The value this checker was built to report.
         *
         * @return the fixed hash code
         */
        @Override
        public int hashCode() {
            return _hash;
        }

        /**
         * <p>Equal to another checker reporting the same hash.
         *
         * @param o the object to compare against
         * @return true if {@code o} is a checker with the same hash
         */
        @Override
        public boolean equals(Object o) {
            return o instanceof FixedHashChecker &&
                   ((FixedHashChecker) o)._hash == _hash;
        }
    }

    /**
     * <p>A registration whose combined hash code is {@code wanted}. The manager
     * builds it from the checker, the type and the method, so the checker's own
     * hash is the xor of the other two against the value wanted.
     *
     * @param wanted the hash code the registration must report
     * @param priority the ordering weight to give it
     * @return a registration to compare
     */
    private static RegisteredChecker checkerWithHash(int wanted, int priority) {
        int base = TYPE.hashCode() ^ METHOD.hashCode();
        return new RegisteredChecker(new FixedHashChecker(wanted ^ base), TYPE, METHOD, priority);
    }

    /**
     * <p>Two registrations of equal priority whose hash codes sit at the two ends
     * of the {@code int} range: the higher hash has to sort first, and a
     * subtraction reports the opposite because it overflows.
     */
    @Test
    public void tieBreakAtTheEndsOfTheIntRangeKeepsItsSign() {
        RegisteredChecker high = checkerWithHash(Integer.MAX_VALUE, 0);
        RegisteredChecker low = checkerWithHash(Integer.MIN_VALUE, 0);

        assertEquals(Integer.MAX_VALUE, high.hashCode());
        assertEquals(Integer.MIN_VALUE, low.hashCode());

        assertTrue("the higher hash did not sort first", high.compareTo(low) > 0);
        assertTrue("the lower hash did not sort last", low.compareTo(high) < 0);
        assertEquals("the comparison is not antisymmetric",
                     -Integer.signum(high.compareTo(low)), Integer.signum(low.compareTo(high)));
    }

    /**
     * <p>Priority still dominates the tie-break, and higher priorities sort first.
     */
    @Test
    public void higherPrioritySortsFirstRegardlessOfHash() {
        RegisteredChecker highPriority = checkerWithHash(Integer.MIN_VALUE, 5);
        RegisteredChecker lowPriority = checkerWithHash(Integer.MAX_VALUE, 1);

        assertTrue("a lower priority sorted first", highPriority.compareTo(lowPriority) < 0);
        assertTrue("a higher priority sorted last", lowPriority.compareTo(highPriority) > 0);
    }

    /**
     * <p>The same registration compares equal to itself, so a set or map keyed on
     * the order does not treat one registration as two.
     */
    @Test
    public void identicalRegistrationsCompareEqual() {
        RegisteredChecker a = checkerWithHash(Integer.MAX_VALUE, 3);
        RegisteredChecker b = checkerWithHash(Integer.MAX_VALUE, 3);

        assertEquals(0, a.compareTo(b));
        assertEquals(a.hashCode(), b.hashCode());
    }
}
