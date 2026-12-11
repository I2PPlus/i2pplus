package net.i2p.router;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import net.i2p.data.i2np.I2NPMessage;

/**
 * <p>Define a mechanism to select what messages are associated with a particular
 * OutNetMessage.  This is used for finding replies to messages.
 *
 */
public interface MessageSelector {

    /**
     * <p>Returns true if the received message matches the selector.
     * If this returns true, the job specified by {@link net.i2p.router.OutNetMessage#getOnReplyJob}
     * will be run for every OutNetMessage associated with this selector
     * (by {@link InNetMessagePool}), after calling setMessage() for that ReplyJob.
     * <p>
     * WARNING this is called from within {@code OutboundMessageSelector.getOriginalMessages()}
     * inside a lock and can lead to deadlocks if the selector does too much in {@link #isMatch}.
     * Until the lock is removed, take care to keep it simple.
     *
     * @param message the received message to test against this selector
     * @return true if the received message is one this selector was waiting for
     */
    public boolean isMatch(I2NPMessage message);

    /**
     * <p>Returns true if the selector should still keep searching for further matches.
     * This is called only if isMatch() returns true.
     * If this returns true, isMatch() will not be called again.
     *
     * @return true to keep searching for further matches, false to stop searching
     */
    public boolean continueMatching();

    /**
     * <p>Returns the # of milliseconds since the epoch after which this selector should
     * stop searching for matches.
     * At some time after expiration, if {@link #continueMatching()} has not returned false,
     * the job specified by {@link net.i2p.router.OutNetMessage#getOnFailedReplyJob}
     * will be run for every OutNetMessage associated with this selector
     * (by OutboundMessageRegistry).
     * @return the number of milliseconds since the epoch at which to stop searching
     */
    public long getExpiration();
}
