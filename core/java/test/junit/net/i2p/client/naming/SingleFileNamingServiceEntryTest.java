package net.i2p.client.naming;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;

import net.i2p.I2PAppContext;
import net.i2p.data.Destination;

import org.junit.Test;

/**
 * <p>What the single-file naming service will and will not write into the hosts file.
 *
 * <p>The file is one entry per line, <code>name=base64</code>, and a reader cuts the
 * line at the first '=' and at the first '#', trims the ends and skips a line that
 * starts with '#'. A name that carries any of those characters is therefore stored
 * under something other than what the caller passed: the entry is written, reported
 * as added, and never resolves again. A name with a line break in it writes two
 * lines, the second of them malformed. A destination with no keys has no base64
 * form at all, and writing that null is an index error in the writer rather than a
 * failed add.
 *
 * @since 0.9.72+
 */
public class SingleFileNamingServiceEntryTest {

    /** <p>A destination with a full set of keys, as a hosts file holds one. */
    private static final String B64 = "-KR6qyfPWXoN~F3UzzYSMIsaRy4quickbrownfoxXSzUQXQdi2Af1TV2UMH3PpPuNu-GwrqihwmLSkPFg4fv4yQQY3E10VeQVuI67dn5vlan3NGMsjqxoXTSHHt7C3nX3szXK90JSoO~tRMDl1xyqtKm94-RpIyNcLXofd0H6b02683CQIjb-7JiCpDD0zharm6SU54rhdisIUVXpi1xYgg2pKVpssL~KCp7RAGzpt2rSgz~RHFsecqGBeFwJdiko-6CYW~tcBcigM8ea57LK7JjCFVhOoYTqgk95AG04-hfehnmBtuAFHWklFyFh88x6mS9sbVPvi-am4La0G0jvUJw9a3wQ67jMr6KWQ~w~bFe~FDqoZqVXl8t88qHPIvXelvWw2Y8EMSF5PJhWw~AZfoWOA5VQVYvcmGzZIEKtFGE7bgQf3rFtJ2FAtig9XXBsoLisHbJgeVb29Ew5E7bkwxvEe9NYkIqvrKvUAt1i55we0Nkt6xlEdhBqg6xXOyIAAAA";

    /**
     * <p>Builds nothing - the service under test reads and writes a file.
     */
    public SingleFileNamingServiceEntryTest() {}

    /**
     * <p>A name that survives the round trip is written and resolves again, so the
     * guard does not touch ordinary entries.
     *
     * @throws Exception if the destination cannot be parsed
     */
    @Test
    public void anOrdinaryNameIsWrittenAndResolves() throws Exception {
        SingleFileNamingService ns = service("ordinary");
        Destination dest = destination();
        assertTrue(ns.put("test.i2p", dest));
        assertEquals(1, ns.size());
        assertEquals(dest, ns.lookup("test.i2p"));
        assertEquals("test.i2p", ns.reverseLookup(dest, null));
        new File(ns.getName()).delete();
    }

    /**
     * <p>A name that a reader would cut short or skip is refused instead of written:
     * an empty name, one padded with spaces, and one carrying the separator, the
     * options marker or a line break. Nothing is added, and the name still does not
     * resolve, which is the point - the old code wrote these and reported success.
     *
     * @throws Exception if the destination cannot be parsed
     */
    @Test
    public void aNameThatCannotBeReadBackIsRefused() throws Exception {
        String[] bad = {"", " ", "  ", " padded", "padded ", "a=b", "a#b", "#lead",
                        "a\nb", "a\rb", "evil\nhost.i2p=" + B64};
        for (String name : bad) {
            SingleFileNamingService ns = service("badname");
            Destination dest = destination();
            assertFalse(name, ns.put(name, dest));
            assertFalse(name, ns.putIfAbsent(name, dest));
            assertEquals(name, 0, ns.size());
            assertNull(name, ns.lookup(name));
        }
    }

    /**
     * <p>An entry whose destination has no base64 form is refused rather than
     * written: a destination with no keys has nothing to store, and the writer used
     * to fail on the null it produced.
     *
     * @throws Exception if the destination cannot be parsed
     */
    @Test
    public void aDestinationWithNoKeysIsRefused() throws Exception {
        SingleFileNamingService ns = service("nokeys");
        Destination empty = new Destination();
        assertFalse(ns.put("test.i2p", empty));
        assertFalse(ns.putIfAbsent("test.i2p", empty));
        assertFalse(ns.put("test.i2p", null));
        assertFalse(ns.putIfAbsent("test.i2p", null));
        assertEquals(0, ns.size());
        assertNull(ns.lookup("test.i2p"));
    }

    /**
     * <p>A null argument to either method of the guard, so a caller that has no name
     * to ask about gets no answer instead of an index error.
     */
    @Test
    public void theGuardAnswersForNull() {
        assertFalse(SingleFileNamingService.isWritableHostname(null));
        assertFalse(SingleFileNamingService.isWritableHostname(""));
        assertTrue(SingleFileNamingService.isWritableHostname("test.i2p"));
    }

    /**
     * <p>A lookup with no name, and a reverse lookup with no destination, answer
     * "nothing" instead of throwing.
     *
     * @throws Exception if the destination cannot be parsed
     */
    @Test
    public void aLookupWithNoArgumentAnswersNothing() throws Exception {
        SingleFileNamingService ns = service("nullargs");
        Destination dest = destination();
        assertTrue(ns.put("test.i2p", dest));
        assertNull(ns.lookup(null, null, null));
        assertNull(ns.reverseLookup(null, null));
        assertEquals(dest, ns.lookup("test.i2p"));
        new File(ns.getName()).delete();
    }

    /**
     * <p>A service over a scratch hosts file, in its own file so each case starts
     * from an empty book.
     *
     * @param tag names the scratch file, so cases do not share one
     * @return the service, with no entries
     */
    private static SingleFileNamingService service(String tag) {
        // Never a path under the source tree: the file is created beside the JVM's
        // scratch directory, and the directory is made before anything writes.
        File dir = new File(System.getProperty("java.io.tmpdir"), "i2p-naming-entry-" + tag);
        assertTrue(dir.getAbsolutePath(), dir.isDirectory() || dir.mkdirs());
        File file = new File(dir, "hosts-" + tag + ".txt");
        file.delete();
        return new SingleFileNamingService(I2PAppContext.getGlobalContext(), file.getAbsolutePath());
    }

    /**
     * <p>A destination with a complete set of keys.
     *
     * @return the destination, parsed from the base64 a hosts file stores
     * @throws Exception if the base64 cannot be parsed
     */
    private static Destination destination() throws Exception {
        Destination dest = new Destination();
        dest.fromBase64(B64);
        return dest;
    }
}
