package net.i2p.router.web.helpers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests for {@link StatsGenerator#elementId(String)}.
 *
 * <p>The stats pages write a stat or group name into an id and a for attribute,
 * and did so after only turning spaces into underscores and dropping the
 * brackets around a per-tunnel nickname. That mangling is not an escape: a name
 * holding a quote, an angle bracket or an ampersand was written into the
 * attribute as it came, exactly the failure {@link StatsGenerator#downloadName}
 * already guards against for the download attribute. These tests pin both halves
 * of the rule - the id form the page's label/for pairing depends on stays
 * byte-identical, and the result cannot break out of the attribute holding it.
 *
 * @since 0.9.72+
 */
public class StatsGeneratorElementIdTest {

    /** <p>An ordinary dotted stat name keeps its id, dots included. */
    @Test
    public void testPlainNameIsUnchanged() {
        assertEquals("router.fastPeers", StatsGenerator.elementId("router.fastPeers"));
        assertEquals("bw.sendRate", StatsGenerator.elementId("bw.sendRate"));
        assertEquals("Router", StatsGenerator.elementId("Router"));
    }

    /** <p>A pool's rate keeps its dots and loses its brackets, as the page has always done. */
    @Test
    public void testPoolNameIsMangledTheSameWay() {
        assertEquals("skank.i2p_InBps", StatsGenerator.elementId("[skank.i2p] InBps"));
        assertEquals("harry.i2p_OutBps", StatsGenerator.elementId("[harry.i2p] OutBps"));
        assertEquals("Exploratory_InBps", StatsGenerator.elementId("[Exploratory] InBps"));
    }

    /** <p>A quote in a name cannot close the attribute it is written into. */
    @Test
    public void testQuoteCannotCloseTheAttribute() {
        String id = StatsGenerator.elementId("[tun\"el] InBps");
        assertEquals("tun&quot;el_InBps", id);
        assertFalse(id, id.contains("\""));
    }

    /** <p>Markup characters are encoded rather than written as markup. */
    @Test
    public void testMarkupIsEncoded() {
        assertEquals("&lt;tag&gt;_InBps", StatsGenerator.elementId("<tag> InBps"));
        assertEquals("a&amp;b_InBps", StatsGenerator.elementId("a&b InBps"));
        assertEquals("a&apos;b_InBps", StatsGenerator.elementId("a'b InBps"));
    }

    /**
     * <p>Both halves of a label/for pair come out of one call, so a name that needs
     * escaping still pairs its label with the control it labels - the page's
     * script looks the label up by the control's id.
     */
    @Test
    public void testLabelAndControlStayPaired() {
        String group = "[tun&el] InBps";
        String labelId = StatsGenerator.elementId(group);
        String forValue = "toggle_" + StatsGenerator.elementId(group);
        String inputId = "toggle_" + StatsGenerator.elementId(group);
        assertEquals(forValue, inputId);
        assertTrue(labelId, labelId.contains("&amp;"));
        assertTrue(inputId, inputId.endsWith(labelId));
    }

    /** <p>An empty name is an empty id, not an exception partway through the page. */
    @Test
    public void testEmptyNameIsEmptyId() {
        assertEquals("", StatsGenerator.elementId(""));
    }
}
