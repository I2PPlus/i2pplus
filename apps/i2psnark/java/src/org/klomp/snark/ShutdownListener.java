/* ShutdownListener - Callback for end of shutdown sequence

   Copyright (C) 2003 Mark J. Wielaard
   This file is part of Snark.
   Licensed under the GPL version 2 or later.
*/

package org.klomp.snark;

/**
 * <p>Callback interface for the end of the shutdown sequence.
 *
 * @since 0.1.0
 */
interface ShutdownListener {
    /**
     * <p>Called when the SnarkShutdown hook has finished shutting down all subcomponents.
     */
    void shutdown();
}
