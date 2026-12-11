package net.i2p.router.peermanager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Properties;

import net.i2p.router.RouterContext;

/**
 * <p>Whether a peer's tunnel build record counts as evidence when the selection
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

    /** <p>Runs the build-history decisions; it holds no state. */
    public ProfileOrganizerBuildHistoryTest() {
    }

    private static RouterContext _ctx;

    /**
     * <p>A {@code TunnelHistory} needs a context for its clock and its rate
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
     * <p>A peer with no record at all is the genuine unknown the scan is meant to
     * find.
     */
    @Test
    public void noRecordIsUnprofiled() {
        assertTrue(ProfileOrganizer.isUnprofiledForBuilds(null));
    }

    /** <p>A record that has seen nothing is the same answer. */
    @Test
    public void emptyRecordIsUnprofiled() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory hist = new TunnelHistory(_ctx, "test.unprof");
        assertTrue(ProfileOrganizer.isUnprofiledForBuilds(hist));
    }

    /** <p>An agreement is evidence. */
    @Test
    public void anAgreementIsEvidence() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory hist = new TunnelHistory(_ctx, "test.unprof.agree");
        hist.incrementAgreedTo();
        assertFalse(ProfileOrganizer.isUnprofiledForBuilds(hist));
    }

    /** <p>A refusal is evidence. */
    @Test
    public void aRejectionIsEvidence() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory hist = new TunnelHistory(_ctx, "test.unprof.reject");
        hist.incrementRejected(TunnelHistory.TUNNEL_REJECT_TRANSIENT_OVERLOAD);
        assertFalse(ProfileOrganizer.isUnprofiledForBuilds(hist));
    }

    /**
     * <p>Never answering is evidence, and this is the case the scan used to get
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

    /**
     * <p>Being asked is evidence as well, and this is the case the record used to
     * miss: an expired build charges only the hop we contacted, so its other
     * hops came out of the failure with no mark at all and were drawn again as
     * fresh unknowns, pass after pass.
     */
    @Test
    public void beingAskedIsEvidence() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory hist = new TunnelHistory(_ctx, "test.unprof.asked");
        hist.incrementAsked();
        assertFalse(ProfileOrganizer.isUnprofiledForBuilds(hist));
    }

    /**
     * <p>The ask records that we probed a peer, not how it answered: it leaves the
     * timeout counters and the acceptance ratio where they were, so it cannot
     * demote anyone or feed a failure gate.
     */
    @Test
    public void askMarkerCarriesNoVerdict() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory hist = new TunnelHistory(_ctx, "test.unprof.neutral");
        for (int i = 0; i < 5; i++) {
            hist.incrementAsked();
        }
        assertEquals(5, hist.getLifetimeAsked());
        assertEquals(0, hist.getLifetimeTimedOut());
        assertEquals(0, hist.getLifetimeRejected());
        // no request answered, no request refused - the ratio stays "no data"
        assertEquals(1.0, hist.getAcceptanceRatio(), 0.0);
    }

    /**
     * <p>The ask survives a profile write and read. Without this the marker is
     * forgotten at the next restart and the pool refills with peers we have
     * already tried.
     *
     * @throws IOException if the scratch profile stream cannot be written
     */
    @Test
    public void askMarkerSurvivesTheProfileRoundTrip() throws IOException {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory hist = new TunnelHistory(_ctx, "test.unprof.asked");
        hist.incrementAsked();
        hist.incrementAsked();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        // addComments=false is what ProfilePersistenceHelper writes; the
        // comments form is the human-readable profile dump and carries no
        // parseable keys.
        hist.store(baos, false);
        Properties props = new Properties();
        props.load(new ByteArrayInputStream(baos.toByteArray()));
        TunnelHistory read = new TunnelHistory(_ctx, "test.unprof.reread");
        read.load(props);
        assertEquals(2, read.getLifetimeAsked());
        assertFalse(ProfileOrganizer.isUnprofiledForBuilds(read));
    }
}
