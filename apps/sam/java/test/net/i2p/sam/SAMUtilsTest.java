package net.i2p.sam;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests SAMUtils standalone parsing logic.
 *
 * @since 0.9.70+
 */
public class SAMUtilsTest {

    @Test
    public void testParseParamsEmpty() throws SAMException {
        java.util.Properties p = SAMUtils.parseParams("");
        assertTrue(p.isEmpty());
    }

    @Test
    public void testParseParamsSingle() throws SAMException {
        java.util.Properties p = SAMUtils.parseParams("key=val");
        assertEquals("val", p.getProperty("key"));
    }

    @Test
    public void testParseParamsMultiple() throws SAMException {
        java.util.Properties p = SAMUtils.parseParams("a=1 b=2 c=3");
        assertEquals("1", p.getProperty("a"));
        assertEquals("2", p.getProperty("b"));
        assertEquals("3", p.getProperty("c"));
    }

    @Test
    public void testParseParamsQuoted() throws SAMException {
        java.util.Properties p = SAMUtils.parseParams("key=\"val ue\"");
        assertEquals("val ue", p.getProperty("key"));
    }

    @Test(expected = SAMException.class)
    public void testParseParamsUnclosedQuote() throws SAMException {
        SAMUtils.parseParams("key=\"unclosed");
    }

    @Test
    public void testParseParamsMixed() throws SAMException {
        java.util.Properties p = SAMUtils.parseParams("a=1 b=\"two words\" c=3");
        assertEquals("1", p.getProperty("a"));
        assertEquals("two words", p.getProperty("b"));
        assertEquals("3", p.getProperty("c"));
    }

    /** <p>A base32 address, in either case, carries no leases and needs a lookup. */
    @Test
    public void testB32AddressRecognized() {
        String key = "eeeqielburnzxcoxkfbduenhtzdcui2yhpnnwzhcgnk4engjqbjtvi";
        assertTrue(SAMUtils.isB32Address(key + ".b32.i2p"));
        assertTrue(SAMUtils.isB32Address(key.toUpperCase(java.util.Locale.US) + ".B32.I2P"));
    }

    /** <p>A name, a bare key, or an empty string is not a base32 address. */
    @Test
    public void testNotB32Address() {
        assertFalse(SAMUtils.isB32Address(""));
        assertFalse(SAMUtils.isB32Address("eeeqielburnzxcoxkfbduenhtzdcui2yhpnnwzhcgnk4engjqbjtvi"));
        assertFalse(SAMUtils.isB32Address("eeeqielburnzxcoxkfbduenhtzdcui2yhpnnwzhcgnk4engjqbjtvi.i2p"));
        assertFalse(SAMUtils.isB32Address("somehost.i2p"));
    }

    /** <p>A full base64 destination already carries its leases, suffix or not. */
    @Test
    public void testFullDestinationIsNotB32Address() {
        StringBuilder sb = new StringBuilder();
        while (sb.length() < 516)
            sb.append('A');
        sb.append(".b32.i2p");
        assertEquals(524, sb.length());
        assertFalse(SAMUtils.isB32Address(sb.toString()));
    }
}
