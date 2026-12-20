package net.i2p.router.web;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Which installs the console will fetch and install an update for. The defect
 * being pinned is the package install: a package upgrade replaces the same jars a
 * console update writes and has no way to know an update got there first, so a
 * router installed by a package manager has to leave updating to that package
 * manager unless the operator hands it back. Before the marker and its key there
 * was one test - can the install directory be written - and a package that made it
 * writable for the service user silently took back updating from the package
 * manager.
 *
 * <p>Everything under test is the decision itself, as four booleans, so no router,
 * config file or install directory is needed.
 *
 * @since 0.9.72+
 */
public class NewsHelperUpdateGateTest {

    /**
     * <p>Runs the gate; it holds no state.
     */
    public NewsHelperUpdateGateTest() {}

    /**
     * <p>An install the router owns, writable and with nothing switched off, is the
     * case that has always worked: the console updates it.
     */
    @Test
    public void testOwnInstallUpdates() {
        assertFalse(NewsHelper.blockedByConfig(false, false, false, false));
    }

    /**
     * <p>A package install is blocked by default, which is the whole point of the
     * key: the default behaviour is the package manager's.
     */
    @Test
    public void testPackageInstallWaitsForThePackageManager() {
        assertTrue(NewsHelper.blockedByConfig(false, false, true, false));
    }

    /**
     * <p>The opt-in works, and only on a package install - setting the key on any
     * other install changes nothing, because there is nothing to opt out of.
     */
    @Test
    public void testPackageInstallOptsIn() {
        assertFalse(NewsHelper.blockedByConfig(false, false, true, true));
        assertFalse(NewsHelper.blockedByConfig(false, false, false, true));
    }

    /**
     * <p>Updating switched off outranks everything, including an install that has
     * opted in: the operator who sets router.updateDisabled means it.
     */
    @Test
    public void testDisabledOutranksTheOptIn() {
        assertTrue(NewsHelper.blockedByConfig(true, false, true, true));
        assertTrue(NewsHelper.blockedByConfig(true, false, false, false));
    }

    /**
     * <p>An install directory that cannot be written is blocked whatever the config
     * says, because the update could not be extracted even if it were fetched - and
     * fetching it is what used to leave a zip nothing could install.
     */
    @Test
    public void testReadOnlyInstallIsBlocked() {
        assertTrue(NewsHelper.blockedByConfig(false, true, false, false));
        assertTrue(NewsHelper.blockedByConfig(false, true, true, true));
    }

    /**
     * <p>The whole table, so a change to one clause shows up as the row it moved
     * rather than as a passing suite.
     */
    @Test
    public void testWholeTable() {
        for (boolean disabled : new boolean[] {false, true}) {
            for (boolean readonly : new boolean[] {false, true}) {
                for (boolean pkg : new boolean[] {false, true}) {
                    for (boolean console : new boolean[] {false, true}) {
                        boolean blocked = NewsHelper.blockedByConfig(disabled, readonly,
                                                                     pkg, console);
                        boolean expected = disabled || readonly || (pkg && !console);
                        String what = "updateDisabled=" + disabled + " baseReadonly=" +
                                      readonly + " packageInstall=" + pkg +
                                      " consoleUpdates=" + console;
                        if (expected) {
                            assertTrue(what, blocked);
                        } else {
                            assertFalse(what, blocked);
                        }
                    }
                }
            }
        }
    }
}
