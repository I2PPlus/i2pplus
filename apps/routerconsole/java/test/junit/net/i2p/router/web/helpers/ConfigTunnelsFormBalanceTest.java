package net.i2p.router.web.helpers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Properties;
import org.junit.Test;

import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelPoolSettings;

/**
 * <p>Unit tests for the table body of one tunnel's tuning form, rendered by
 * {@link ConfigTunnelsHelper#renderForm}.
 * <p>The form opened a {@code <tbody>} only on its anonymity-warning path and
 * closed it on every path, so a tunnel with no 0-hop warning - the ordinary
 * case - emitted a closing tag with nothing open, and its option rows sat
 * outside any table section. The crawl of the console counted one stray
 * {@code </tbody>} per configured tunnel: 17 on a router with 17 tunnels.
 */
public class ConfigTunnelsFormBalanceTest {

    /**
     * <p>A helper whose context can be handed in, since the context field of the
     * base helper is only reachable from a subclass.
     */
    private static class TestHelper extends ConfigTunnelsHelper {
        /**
         * <p>Binds the context the form reads its warnings from.
         *
         * @param context the context to render against
         */
        void bind(RouterContext context) {_context = context;}
    }

    /**
     * <p>A pool at the given hop length and quantity, with no variance and no
     * unknown options to render.
     *
     * @param length hops that pool is set to, 0 for a pool with none of its own
     * @param quantity tunnels of that pool
     * @return the settings to render
     */
    private static TunnelPoolSettings pool(int length, int quantity) {
        TunnelPoolSettings settings = mock(TunnelPoolSettings.class);
        when(settings.getLength()).thenReturn(length);
        when(settings.getLengthVariance()).thenReturn(0);
        when(settings.getTotalQuantity()).thenReturn(quantity);
        when(settings.getBackupQuantity()).thenReturn(0);
        when(settings.getUnknownOptions()).thenReturn(new Properties());
        return settings;
    }

    /**
     * <p>Renders one tunnel's form against a mocked router.
     *
     * @param inLength hops the inbound pool is set to
     * @param outLength hops the outbound pool is set to
     * @return the rendered markup
     */
    private static String render(int inLength, int outLength) {
        TestHelper helper = new TestHelper();
        RouterContext context = mock(RouterContext.class);
        when(context.router()).thenReturn(mock(Router.class));
        helper.bind(context);
        StringBuilder buf = new StringBuilder(2048);
        helper.renderForm(buf, 1, "tunnel.1", "Test tunnel", pool(inLength, 3), pool(outLength, 3));
        return buf.toString();
    }

    /**
     * <p>How many times a literal occurs.
     *
     * @param needle the tag to count
     * @param s the markup to scan
     * @return the number of occurrences
     */
    private static int count(String needle, String s) {
        int n = 0;
        for (int i = s.indexOf(needle); i >= 0; i = s.indexOf(needle, i + 1)) {n++;}
        return n;
    }

    /**
     * <p>The ordinary case: a tunnel with no warning at all still opens the table
     * body it closes.
     */
    @Test
    public void ordinaryTunnelOpensTheBodyItCloses() {
        String form = render(2, 2);
        assertEquals("tbody opens", 1, count("<tbody>", form));
        assertEquals("tbody closes", 1, count("</tbody>", form));
    }

    /**
     * <p>The warning case keeps the balance too - the body used to be opened here
     * and nowhere else, so this is the half of the pair that already worked.
     */
    @Test
    public void warningTunnelOpensTheBodyOnce() {
        String form = render(0, 0);
        assertEquals("tbody opens", 1, count("<tbody>", form));
        assertEquals("tbody closes", 1, count("</tbody>", form));
        assertTrue("warning row missing", form.contains("tunnelwarn"));
    }

    /**
     * <p>Every warning row sits inside the body, not after its close - the 1-hop,
     * long-tunnel and high-quantity warnings used to be written outside any
     * {@code <tbody>} at all.
     */
    @Test
    public void warningRowsAreInsideTheBody() {
        String form = render(1, 1);
        int open = form.indexOf("<tbody>");
        int close = form.indexOf("</tbody>");
        assertTrue("no body opened", open >= 0 && close > open);
        int warn = form.indexOf("<tr class=tunnelwarn>");
        assertTrue("warning row outside the body", warn > open && warn < close);
    }

    /**
     * <p>The option rows are inside the body as well, and the body is closed
     * before the form's own markup ends.
     */
    @Test
    public void optionRowsAreInsideTheBody() {
        String form = render(2, 2);
        int open = form.indexOf("<tbody>");
        int close = form.indexOf("</tbody>");
        int options = form.indexOf("<tr class=options>");
        assertTrue("no option rows", options >= 0);
        assertTrue("option rows outside the body", options > open && options < close);
    }
}
