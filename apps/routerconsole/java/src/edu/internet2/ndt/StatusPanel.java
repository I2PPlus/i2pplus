package edu.internet2.ndt;

import com.vuze.plugins.mlab.tools.ndt.swingemu.*;

/**
 * <p>Class that displays status of tests being run. It also provides methods to
 * set status message, record intention to stop tests, and to fetch the status
 * of whether the test is to be stopped.
 */

/**
 * <p>Swing-free status panel; the display methods are no-ops and only the
 * stop flag is tracked.
 */
public class StatusPanel extends JPanel {
    /**
     * <p>Compiler generated constant that is not related to current classes'
     * specific functionality.
     */
    private static final long serialVersionUID = 2609233901130079136L;

    /** <p>Set to stop the test run. */
    private boolean _bStop = false;

    /*
     * Constructor
     *
     * @param testsNum Total number of tests scheduled to be run
     *
     * @param sParamaEnableMultiple String indicating whether multiple tests
     *                              have been scheduled
     */
    /**
     * <p>Explicit no-arg body; the parameters are unused in this swing-free build.
     *
     * @param iParamTestsNum total number of tests scheduled to be run
     * @param sParamEnableMultiple string indicating whether multiple tests have been scheduled
     */
    public StatusPanel(int iParamTestsNum, String sParamEnableMultiple) {}

    /**
     * <p>Get intention to stop tests.
     *
     * @return boolean indicating intention to stop or not
     *
     */
    public synchronized boolean wantToStop() {return _bStop;}

    /**
     * <p>End the currently running test
     * Cannot be restarted.
     *
     */
    public synchronized void endTest() {_bStop = true;}

    /**
     * <p>Sets a string explaining progress of tests.
     *
     * @param sParamText String status of test-run
     *
     */
    public void setText(String sParamText) {}

}
