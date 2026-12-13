package net.i2p.servlet.filters;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>When the console demands a login. The advanced-settings help page documents
 * {@code routerconsole.enforceLogin=true} as "the router console will require login
 * authentication", with the default false so a router that has no password set is
 * still readable. The filter read that key negated, so the documented setting did
 * the opposite of what it says: true left every page open, and only false demanded
 * a login. These cases pin the documented sense of both halves of the decision.
 *
 * @since 0.9.72+
 */
public class AuthFilterEnforceLoginTest {

    /** <p>Runs the cases; the decision under test is a pair of static helpers. */
    public AuthFilterEnforceLoginTest() {}

    /** <p>An unset key is the documented default: no login demanded.</p> */
    @Test
    public void testUnsetKeyIsNotEnforced() {
        assertFalse("an unset enforceLogin must not demand a login",
                    AuthFilter.enforceLogin(null));
        assertFalse("an empty value must not demand a login",
                    AuthFilter.enforceLogin(""));
    }

    /**
     * <p>The documented effect of the setting: true demands a login even on a router
     * with no password configured. The filter used to negate the value, so this is
     * the case that silently did nothing.
     */
    @Test
    public void testTrueIsEnforced() {
        assertTrue(AuthFilter.enforceLogin("true"));
        assertTrue("the value is read case-insensitively",
                   AuthFilter.enforceLogin("TRUE"));
    }

    /** <p>False, spelled out, is the same as the default.</p> */
    @Test
    public void testFalseIsNotEnforced() {
        assertFalse(AuthFilter.enforceLogin("false"));
    }

    /** <p>Anything that is not the word true does not demand a login.</p> */
    @Test
    public void testNotABooleanIsNotEnforced() {
        assertFalse(AuthFilter.enforceLogin("yes"));
        assertFalse(AuthFilter.enforceLogin("1"));
    }

    /**
     * <p>The gate itself: a configured password demands authentication on its own,
     * as does the enforceLogin setting, and only a router with neither is served
     * without one.
     */
    @Test
    public void testEitherConditionDemandsAuth() {
        assertFalse("no password and no enforcement is the open default",
                    AuthFilter.authRequired(false, false));
        assertTrue("a configured password demands auth",
                   AuthFilter.authRequired(false, true));
        assertTrue("enforcement demands auth even with no password set",
                   AuthFilter.authRequired(true, false));
        assertTrue(AuthFilter.authRequired(true, true));
    }
}
