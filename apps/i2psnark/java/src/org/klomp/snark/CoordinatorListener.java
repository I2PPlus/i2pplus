/* CoordinatorListener.java - Callback when a peer changes state

   Copyright (C) 2003 Mark J. Wielaard
   This file is part of Snark.
   Licensed under the GPL version 2 or later.
*/

package org.klomp.snark;

import net.i2p.data.Hash;

/**
 * <p>Callback interface for monitoring PeerCoordinator state changes.
 *
 * <p>This interface is used to notify listeners of:
 *
 * <ul>
 *   <li>Peer state changes (connection, disconnection, choking, etc.)</li>
 *   <li>MetaInfo reception in magnet link mode</li>
 *   <li>Upload slot limit violations</li>
 *   <li>Status messages for user display</li>
 * </ul>
 *
 * @see PeerCoordinator
 * @since 0.1.0
 */
interface CoordinatorListener {
    /**
     * <p>Called when the PeerCoordinator notices a change in the state of a peer.
     *
     * @param coordinator the PeerCoordinator reporting the change
     * @param peer the peer whose state changed
     */
    void peerChange(PeerCoordinator coordinator, Peer peer);

    /**
     * <p>Called when the PeerCoordinator got the MetaInfo via magnet.
     *
     * @param coordinator the PeerCoordinator that retrieved the metadata
     * @param metainfo the torrent metadata parsed out of the magnet URI
     * @since 0.8.4
     */
    void gotMetaInfo(PeerCoordinator coordinator, MetaInfo metainfo);

    /**
     * <p>Checks if the given number of uploaders exceeds the per-torrent upload limit.
     *
     * @param uploaders the current number of uploaders
     * @return true if over the limit, false otherwise
     */
    public boolean overUploadLimit(int uploaders);

    /**
     * <p>Adds a status message for display to the user.
     *
     * @param message the status text to display to the user
     */
    public void addMessage(String message);

    /**
     * <p>Is the given hash banned?
     *
     * @param h the torrent's info hash, checked against the ban list
     * @return true if banned
     * @since 0.9.71
     */
    public boolean isBanned(Hash h);

    /**
     * <p>Ban the given hash.
     *
     * @param h the torrent's info hash to add to the ban list
     * @since 0.9.71
     */
    public void ban(Hash h);
}
