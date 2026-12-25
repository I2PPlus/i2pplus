package net.i2p.addressbook;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import net.i2p.client.naming.HostTxtEntry;

/**
 * <p>How long the parts of a host.txt line may be.
 *
 * <p>A subscription is somebody else's text, and the parser checked only that a line
 * had a name and a destination on it. One line of it could carry a destination of any
 * length the author chose, and it was kept: in the map for the whole subscription, in
 * the blockfile index - which writes an entry's destination and properties in at most
 * 65,535 bytes, so an entry past that cannot be written back at all - and handed to
 * every lookup of that name.
 *
 * @since 0.9.72+
 */
public class HostTxtParserLengthTest {

    /** <p>A destination of the longest length the address book accepts. */
    private static final String LONG_DEST = repeat('a', 616);

    /**
     * <p>Builds nothing - the parser is a static taking the line.
     */
    public HostTxtParserLengthTest() {
    }

    /**
     * <p>A host name at the naming spec's ceiling still parses; one character more is
     * not a host name and the line is dropped.
     */
    @Test
    public void aHostNameOverTheSpecCeilingIsDropped() {
        assertNotNull(HostTxtParser.parse(repeat('a', 67) + "=" + LONG_DEST, false));
        assertNull(HostTxtParser.parse(repeat('a', 68) + "=" + LONG_DEST, false));
    }

    /**
     * <p>A destination at the address book's own maximum is accepted - that maximum is
     * what its own base64 check allows - and one byte more is refused before it is
     * stored or looked up.
     */
    @Test
    public void aDestinationOverTheAddressBookMaximumIsDropped() {
        HostTxtEntry at = HostTxtParser.parse("example.i2p=" + LONG_DEST, false);
        assertNotNull(at);
        assertEquals(616, at.getDest().length());
        assertNull(HostTxtParser.parse("example.i2p=" + LONG_DEST + "a", false));
    }

    /**
     * <p>Properties too long for the store are dropped and the entry is kept: the name
     * and the destination are still worth having, and an entry that cannot be written
     * back is worse than one with its properties missing.
     */
    @Test
    public void overLongPropertiesAreDroppedAndTheEntryKept() {
        String line = "example.i2p=" + LONG_DEST + "#!key=" + repeat('v', 4*1024);
        HostTxtEntry e = HostTxtParser.parse(line, false);
        assertNotNull(e);
        assertEquals("example.i2p", e.getName());
        assertEquals(LONG_DEST, e.getDest());
        assertNull(e.getProps());
    }

    /**
     * <p>Properties under the limit are kept, so the bound does not quietly discard
     * what a normal subscription carries.
     */
    @Test
    public void ordinaryPropertiesSurvive() {
        HostTxtEntry e = HostTxtParser.parse("example.i2p=" + LONG_DEST + "#!key=value", false);
        assertNotNull(e);
        assertNotNull(e.getProps());
        assertEquals("value", e.getProps().getProperty("key"));
    }

    /**
     * <p>A command-only line - a leading #! with no name and no destination - is nothing
     * once its properties are dropped, so the whole entry goes rather than a nameless
     * one being filed under a null key.
     */
    @Test
    public void aCommandOnlyLineWithOverLongPropertiesIsDropped() {
        assertNotNull(HostTxtParser.parse("#!key=value", true));
        assertNull(HostTxtParser.parse("#!key=" + repeat('v', 4*1024), true));
    }

    /**
     * <p>Repeats a character into a string of the given length.
     *
     * @param c the character to repeat
     * @param count number of characters in the result
     * @return a string {@code count} characters long
     */
    private static String repeat(char c, int count) {
        StringBuilder buf = new StringBuilder(count);
        for (int i = 0; i < count; i++)
            buf.append(c);
        return buf.toString();
    }
}
