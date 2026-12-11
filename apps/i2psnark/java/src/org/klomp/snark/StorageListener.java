/* StorageListener.java - Interface used as callback when storage changes.
   Copyright (C) 2003 Mark J. Wielaard
   This file is part of Snark.
   Licensed under the GPL version 2 or later.
*/

package org.klomp.snark;

/**
 * <p>Callback interface for monitoring Storage state changes and progress.
 *
 * <p>This interface is used by Storage to report:
 *
 * <ul>
 *   <li>File creation and allocation events</li>
 *   <li>Piece verification progress and results</li>
 *   <li>Storage completion status</li>
 *   <li>Status messages for user display</li>
 * </ul>
 *
 * @see Storage
 * @since 0.1.0
 */
interface StorageListener {
    /**
     * <p>Called when the storage creates a new file of a given length.
     *
     * @param storage the torrent storage the event came from
     * @param name the file name
     * @param length the file length
     */
    void storageCreateFile(Storage storage, String name, long length);

    /**
     * <p>Called to indicate that length bytes have been allocated.
     *
     * @param storage the torrent storage the event came from
     * @param length the number of bytes allocated
     */
    void storageAllocated(Storage storage, long length);

    /**
     * <p>
     * Called when storage is being checked and the num piece of that total pieces has been checked.
     * When the piece hash matches the expected piece hash checked will be true, otherwise it will
     * be false.
     *
     * @param storage the torrent storage the event came from
     * @param num the piece number
     * @param checked whether the piece hash matches
     */
    void storageChecked(Storage storage, int num, boolean checked);

    /**
     * <p>Called when all pieces in the storage have been checked. Does not mean that the storage is
     * complete, just that the state of the storage is known.
     *
     * @param storage the torrent storage the event came from
     */
    void storageAllChecked(Storage storage);

    /**
     * <p>Called the one time when the data is completely received and checked.
     *
     * @param storage the torrent storage the event came from
     */
    void storageCompleted(Storage storage);

    /**
     * <p>Resets the peer's wanted pieces table. Call after the storage double-check fails.
     *
     * @param storage the storage being checked
     */
    void setWantedPieces(Storage storage);

    /**
     * <p>Adds a status message for display to the user.
     *
     * @param message the message to display
     */
    void addMessage(String message);
}
