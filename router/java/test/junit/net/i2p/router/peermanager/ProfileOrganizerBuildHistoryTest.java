package net.i2p.router.peermanager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.router.RouterContext;

/**
 * Whether a peer's tunnel build record counts as evidence when the selection
 * looks for peers to profile.
 * <p>
 * The unproven-preference scan draws unknown peers first, and it decided
 * "unknown" from agreements and rejections only. A peer asked twenty times and
 * answering none has no agreement and no rejection, so it read as a blank and
 * was picked first - for the exploratory gateway, the hop every build request
 * and RouterInfo lookup we send rides through.
 *
 * @since 0.9.72+
 */
public class ProfileOrganizerBuildHistoryTest {

    /** Runs the build-history decisions; it holds no state. */
    public ProfileOrganizerBuildHistoryTest() {
    }

    private static RouterContext _ctx;

    /**
     * A {@code TunnelHistory} needs a context for its clock and its rate
     * stats. A context that cannot be built skips the class rather than
     * failing it, since nothing here needs a running router.
     */
    @BeforeClass
    public static void checkContext() {
        try {
            _ctx = new RouterContext(null);
        } catch (Exception e) {
            _ctx = null;
        }
    }

    /**
     * A peer with no record at all is the genuine unknown the scan is meant to
     * find.
     */
    @Test
    public void noRecordIsUnprofiled() {
        assertTrue(ProfileOrganizer.isUnprofiledForBuilds(null));
    }

    /** A record that has seen nothing is the same answer. */
    @Test
    public void emptyRecordIsUnprofiled() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory hist = new TunnelHistory(_ctx, "test.unprof");
        assertTrue(ProfileOrganizer.isUnprofiledForBuilds(hist));
    }

    /** An agreement is evidence. */
    @Test
    public void anAgreementIsEvidence() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory hist = new TunnelHistory(_ctx, "test.unprof.agree");
        hist.incrementAgreedTo();
        assertFalse(ProfileOrganizer.isUnprofiledForBuilds(hist));
    }

    /** A refusal is evidence. */
    @Test
    public void aRejectionIsEvidence() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory hist = new TunnelHistory(_ctx, "test.unprof.reject");
        hist.incrementRejected(TunnelHistory.TUNNEL_REJECT_TRANSIENT_OVERLOAD);
        assertFalse(ProfileOrganizer.isUnprofiledForBuilds(hist));
    }

    /**
     * Never answering is evidence, and this is the case the scan used to get
     * backwards: a silent peer has neither an agreement nor a rejection, and it
     * was preferred as the hop carrying our own builds.
     */
    @Test
    public void silenceIsEvidence() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory hist = new TunnelHistory(_ctx, "test.unprof.silent");
        for (int i = 0; i < 20; i++) {
            hist.incrementTimedOut();
        }
        // the two counters the old rule read are both still zero here
        assertEquals(0, hist.getLifetimeAgreedTo());
        assertEquals(0, hist.getLifetimeRejected());
        assertFalse(ProfileOrganizer.isUnprofiledForBuilds(hist));
    }
}
