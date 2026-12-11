package net.i2p.router.dummy;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import java.io.Writer;
import java.util.Collections;
import java.util.Set;
import net.i2p.data.Hash;
import net.i2p.router.PeerManagerFacade;
import net.i2p.router.peermanager.PeerTestJob;

/**
 * <p>Manage peer references and keep them up to date so that when asked for peers,
 * it can provide appropriate peers according to the criteria provided.  This
 * includes periodically queueing up outbound messages to the peers to test them.
 *
 */
public class DummyPeerManagerFacade implements PeerManagerFacade {
    /**
     * <p>Constructor. Every peer operation is an empty stub, so a bare instance is
     * already a complete dummy peer manager.
     */
    public DummyPeerManagerFacade() {}

    @Override
    public void shutdown() { /* Intentionally empty - dummy implementation */ }
    public void startup() { /* Intentionally empty - dummy implementation */ }
    public void restart() { /* Intentionally empty - dummy implementation */ }
    public void renderStatusHTML(Writer out) { /* Intentionally empty - dummy implementation */ }
    public Set<Hash> getPeersByCapability(char capability) {return Collections.emptySet();}
    public int countPeersByCapability(char capability) {return 0;}
    public void setCapabilities(Hash peer, String caps) { /* Intentionally empty - dummy implementation */ }
    public void removeCapabilities(Hash peer) { /* Intentionally empty - dummy implementation */ }
    public PeerTestJob getPeerTestJob() {return null;}
}
