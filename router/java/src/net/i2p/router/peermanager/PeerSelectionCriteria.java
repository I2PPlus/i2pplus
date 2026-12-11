package net.i2p.router.peermanager;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

/**
 * <p>Defines the criteria for selecting a set of peers for use when searching the
 * PeerManager.
 * <p>
 * Only used by {@link PeerTestJob} (PURPOSE_TEST).
 *
 * @since moved from router to peermanager in 0.9.40
 */
class PeerSelectionCriteria {
    /** <p>The peers will be used for a test message. */
    public static final int PURPOSE_TEST = 1;

    /**
     * <p>Leaves the minimum, the maximum and the purpose at 0, which matches no peer set;
     * the setters below must fill them in before the criteria are used.
     */
    PeerSelectionCriteria() {}

    /** <p>Fewest peers the caller can accept. */
    private int _minReq;
    /** <p>Most peers the caller will take. */
    private int _maxReq;
    /** <p>What the peers are for, from the constants above. */
    private int _purpose;

    /**
     * <p>Minimum number of peers required.
     *
     * @return the minimum number of peers
     */
    public int getMinimumRequired() { return _minReq; }
    /**
     * <p>The minimum number of peers required.
     *
     * @param min the minimum number of peers
     */
    public void setMinimumRequired(int min) { _minReq = min; }
    /**
     * <p>Maximum number of peers required.
     *
     * @return the maximum number of peers
     */
    public int getMaximumRequired() { return _maxReq; }
    /**
     * <p>The maximum number of peers required.
     *
     * @param max the maximum number of peers
     */
    public void setMaximumRequired(int max) { _maxReq = max; }
    /**
     * <p>Purpose for which the peers will be used.
     *
     * @return a {@link #PURPOSE_TEST} constant naming why the selected peers
     * will be used, or 0 if no purpose has been set
     */
    public int getPurpose() { return _purpose; }
    /**
     * <p>The purpose for which the peers will be used.
     *
     * @param purpose a PURPOSE_ constant, naming why the peers will be used
     */
    public void setPurpose(int purpose) { _purpose = purpose; }
}
