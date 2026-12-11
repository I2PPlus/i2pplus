package net.i2p.router.web.helpers;

import java.io.StringWriter;
import java.util.SortedMap;
import java.util.TreeMap;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import net.i2p.router.CommSystemFacade;
import net.i2p.router.RouterContext;
import net.i2p.router.transport.Transport;
import net.i2p.stat.StatManager;

/**
 * <p>Tests which fragments {@link PeerHelper#renderFragment} owns. The ring grid
 * is the one fragment of the summary view, the view with no transport tab
 * selected, so it renders without a transport lookup; every other id, and every
 * id on a transport view, still renders nothing.
 *
 * @since 0.9.72+
 */
public class PeerHelperFragmentRingsTest {

    /**
     * <p>{@code HelperBase._context} is protected and set from the JSP's context id,
     * so a test reaches it the way a subclass does.
     */
    private static class TestHelper extends PeerHelper {
        void useContext(RouterContext ctx) {_context = ctx;}
    }

    /**
     * <p>A helper wired to a mocked context, rendering into a fresh writer.
     *
     * @param dummy whether the mocked comm system is the dummy one, which
     *              renders no fragment at all
     * @param transport the transport tab selected, null for the summary view
     * @param out where the fragment markup is captured
     * @return the helper to call
     */
    private PeerHelper helper(boolean dummy, String transport, StringWriter out) {
        CommSystemFacade comm = mock(CommSystemFacade.class);
        when(comm.isDummy()).thenReturn(dummy);
        SortedMap<String, Transport> transports = new TreeMap<String, Transport>();
        when(comm.getTransports()).thenReturn(transports);
        RouterContext ctx = mock(RouterContext.class);
        when(ctx.commSystem()).thenReturn(comm);
        // No rates are registered, so every ring renders its empty value.
        when(ctx.statManager()).thenReturn(mock(StatManager.class));
        TestHelper helper = new TestHelper();
        helper.useContext(ctx);
        helper.setTransport(transport);
        helper.storeWriter(out);
        return helper;
    }

    /**
     * <p>The summary view's ring grid comes back as one complete element, which is
     * what the page's ring refresh loop replaces.
     *
     * @throws Exception if the fragment cannot be written to the page
     */
    @Test
    public void ringGridRendersOnTheSummaryView() throws Exception {
        StringWriter out = new StringWriter();
        helper(false, null, out).renderFragment("peerstats");
        String html = out.toString();
        assertTrue("missing the ring container: " + html, html.startsWith("<div id=peerstats>"));
        assertTrue("missing the ring cells", html.contains("ring-cell"));
        assertTrue("the element is not closed", html.endsWith("</div>"));
    }

    /**
     * <p>A ring refresh asks for one element, not the transport summary beside it.
     *
     * @throws Exception if the fragment cannot be written to the page
     */
    @Test
    public void otherIdsRenderNothingOnTheSummaryView() throws Exception {
        StringWriter out = new StringWriter();
        helper(false, null, out).renderFragment("transportSummary");
        assertEquals("", out.toString());
    }

    /**
     * <p>The transport views have no ring grid to refresh, so a ring request there
     * is answered with nothing rather than a second copy of the summary rings.
     *
     * @throws Exception if the fragment cannot be written to the page
     */
    @Test
    public void ringGridRendersNothingWhenATransportIsSelected() throws Exception {
        StringWriter out = new StringWriter();
        helper(false, "ntcp", out).renderFragment("peerstats");
        assertEquals("", out.toString());
    }

    /**
     * <p>A dummy comm system has no peers to ring about.
     *
     * @throws Exception if the fragment cannot be written to the page
     */
    @Test
    public void nothingRendersForADummyCommSystem() throws Exception {
        StringWriter out = new StringWriter();
        helper(true, null, out).renderFragment("peerstats");
        assertEquals("", out.toString());
    }
}
