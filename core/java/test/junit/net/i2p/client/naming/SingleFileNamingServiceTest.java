package net.i2p.client.naming;

import static org.hamcrest.CoreMatchers.*;
import static org.hamcrest.MatcherAssert.assertThat;

import junit.framework.TestCase;

import net.i2p.I2PAppContext;
import net.i2p.data.Destination;

import java.io.File;
import java.util.Collections;
import java.util.Map;
import java.util.Properties;

/**
 * <p>The single-file naming service - one hosts file, read and written by name. The name
 * resolves against the context's addressbook directory, so the fixtures give the
 * context a scratch data directory instead of letting it write in the source tree.
 *
 * @since 0.9.72+
 */
public class SingleFileNamingServiceTest extends TestCase {

    /**
     * <p>Runs one naming-service case; each case gets its own scratch data directory
     * from setUp().
     */
    public SingleFileNamingServiceTest() {}

    /** <p>The context the service resolves a relative file name against. */
    private I2PAppContext _context;
    /** <p>The scratch directory standing in for the data directory. */
    private File _dataDir;

    @Override
    public void setUp() {
        // The service writes its file under the context's data directory, so give it
        // one under the JVM's scratch directory rather than the source tree.
        _dataDir = new File(System.getProperty("java.io.tmpdir"),
                            "i2p-naming-test-" + System.nanoTime());
        assertTrue(_dataDir.mkdirs());
        Properties props = new Properties();
        props.setProperty("i2p.dir.config", _dataDir.getAbsolutePath());
        props.setProperty("loggerConfigLocation", new File(_dataDir, "no-logger.config").getPath());
        _context = new I2PAppContext(props);
    }

    @Override
    public void tearDown() {
        // The service resolves a relative name against the context's addressbook
        // directory, not the cwd, so delete what it actually wrote - wherever that is.
        _context.addressbookFile("testhosts.txt").delete();
        deleteTree(_dataDir);
    }

    /**
     * <p>Removes the scratch directory and the directories the context created in it.
     *
     * @param dir the directory to remove
     */
    private static void deleteTree(File dir) {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isDirectory()) {deleteTree(f);}
                else {f.delete();}
            }
        }
        dir.delete();
    }

    /**
     * <p>A name is added, replaced and removed, and the forward and reverse lookups
     * follow the file: an empty file reads as no entries and no name, and a replaced
     * name leaves the destination it no longer points at unresolvable.
     *
     * @throws Exception if a destination cannot be parsed or the file written
     */
    public void testAddRemoveLookup() throws Exception {
        String testB64 = "-KR6qyfPWXoN~F3UzzYSMIsaRy4quickbrownfoxXSzUQXQdi2Af1TV2UMH3PpPuNu-GwrqihwmLSkPFg4fv4yQQY3E10VeQVuI67dn5vlan3NGMsjqxoXTSHHt7C3nX3szXK90JSoO~tRMDl1xyqtKm94-RpIyNcLXofd0H6b02683CQIjb-7JiCpDD0zharm6SU54rhdisIUVXpi1xYgg2pKVpssL~KCp7RAGzpt2rSgz~RHFsecqGBeFwJdiko-6CYW~tcBcigM8ea57LK7JjCFVhOoYTqgk95AG04-hfehnmBtuAFHWklFyFh88x6mS9sbVPvi-am4La0G0jvUJw9a3wQ67jMr6KWQ~w~bFe~FDqoZqVXl8t88qHPIvXelvWw2Y8EMSF5PJhWw~AZfoWOA5VQVYvcmGzZIEKtFGE7bgQf3rFtJ2FAtig9XXBsoLisHbJgeVb29Ew5E7bkwxvEe9NYkIqvrKvUAt1i55we0Nkt6xlEdhBqg6xXOyIAAAA";
        Destination testDest = new Destination();
        testDest.fromBase64(testB64);
        String testB642 = "24SmhWiRDm-GzpV5Gq2sXhuvPpa1OihY7rkxQO4aHy5qKjr6zmEnZ3xQXdkFJJ0Z1lKy73XRmgCyys02G25Hl3cuxlZ2fNbp6KhOzlRKpOIAWFdSWZNF4Fp7sos0x-a-9fxOWnwwQ9MFcRYwixE~iCZf4JG~-Pd-MHgAuDhIX0P3~GmfUvo~9xPjof1ZsnaOV1zC0XUkHxZA5D6V0Bse~Ptfb66lPNcgBxIEntCStBAy~rTjaA3SdAufG29IRWDscpFq1-D4XPaXHnlXu7n7WdpFEM8WWd3ebUMqnq8XvLL1eqoWYzKCe3aaavC3W6~pJp8cxKl2IKrhvSFatHZ0chRg3B4~ja1Cxmw1psisplSkJqMnF921E6pury0i6GH52XAVoj4iiDY~EAvqDhzG-ThwlzTs~2JKzslwxOrD2ejd-dcKdi4i9xvi2JQ4Ib2Mw2ktaQhuAw3Y9EkqAs7oriQQN8N8dwIoYkJLfvh7ousm0iKJJvMt3s55PccM46SoAAAA";
        Destination testDest2 = new Destination();
        testDest2.fromBase64(testB642);

        SingleFileNamingService ns = new SingleFileNamingService(_context, "testhosts.txt");

        // testhosts.txt is empty.
        assertThat(ns.size(), is(equalTo(0)));
        assertThat(ns.getEntries(), is(equalTo(Collections.EMPTY_MAP)));
        assertThat(ns.lookup("test.i2p"), is(nullValue()));
        assertThat(ns.reverseLookup(testDest), is(nullValue()));

        // First put should add the hostname.
        ns.put("test.i2p", testDest);
        assertThat(ns.size(), is(equalTo(1)));
        assertThat(ns.getEntries().size(), is(equalTo(1)));
        assertThat(ns.lookup("test.i2p"), is(equalTo(testDest)));
        assertThat(ns.reverseLookup(testDest), is(equalTo("test.i2p")));

        // Second put should replace the first.
        ns.put("test.i2p", testDest2);
        assertThat(ns.size(), is(equalTo(1)));
        assertThat(ns.lookup("test.i2p"), is(equalTo(testDest2)));
        assertThat(ns.reverseLookup(testDest2), is(equalTo("test.i2p")));
        assertThat(ns.lookup("test.i2p"), is(not(equalTo(testDest))));
        assertThat(ns.reverseLookup(testDest), is(nullValue()));

        // Removing the hostname should give an empty file again.
        ns.remove("test.i2p");
        assertThat(ns.lookup("test.i2p"), is(nullValue()));
        assertThat(ns.reverseLookup(testDest2), is(nullValue()));
        // Odd quirk:
        // - When running this test with Ant, the above lookups don't update
        //   size, but getEntries() does.
        // - When running this test with Gradle, the above lookups correctly
        //   update size.
        // So we can't enforce it either way until we know why.
        // TODO: Figure out the discrepancy here.
        // assertThat(ns.size(), is(equalTo(1)));
        assertThat(ns.getEntries(), is(equalTo(Collections.EMPTY_MAP)));
        assertThat(ns.size(), is(equalTo(0)));
    }

    /**
     * <p>A limit, a skip and a startsWith filter page through the five names of a book,
     * each applied in the order the service applies them, and with none of them the
     * whole book comes back.
     *
     * @throws Exception if a destination cannot be parsed or the file written
     */
    public void testGetEntriesSkipLimit() throws Exception {
        String testB64 = "-KR6qyfPWXoN~F3UzzYSMIsaRy4quickbrownfoxXSzUQXQdi2Af1TV2UMH3PpPuNu-GwrqihwmLSkPFg4fv4yQQY3E10VeQVuI67dn5vlan3NGMsjqxoXTSHHt7C3nX3szXK90JSoO~tRMDl1xyqtKm94-RpIyNcLXofd0H6b02683CQIjb-7JiCpDD0zharm6SU54rhdisIUVXpi1xYgg2pKVpssL~KCp7RAGzpt2rSgz~RHFsecqGBeFwJdiko-6CYW~tcBcigM8ea57LK7JjCFVhOoYTqgk95AG04-hfehnmBtuAFHWklFyFh88x6mS9sbVPvi-am4La0G0jvUJw9a3wQ67jMr6KWQ~w~bFe~FDqoZqVXl8t88qHPIvXelvWw2Y8EMSF5PJhWw~AZfoWOA5VQVYvcmGzZIEKtFGE7bgQf3rFtJ2FAtig9XXBsoLisHbJgeVb29Ew5E7bkwxvEe9NYkIqvrKvUAt1i55we0Nkt6xlEdhBqg6xXOyIAAAA";
        Destination testDest = new Destination();
        testDest.fromBase64(testB64);

        SingleFileNamingService ns = new SingleFileNamingService(_context, "testhosts.txt");
        for (int i = 0; i < 5; i++) {
            ns.put("host" + i + ".i2p", testDest);
        }
        assertThat(ns.size(), is(equalTo(5)));

        // limit returns only the first entries
        Properties opts = new Properties();
        opts.setProperty("limit", "2");
        Map<String, Destination> limited = ns.getEntries(opts);
        assertThat(limited.size(), is(equalTo(2)));
        assertThat(limited.containsKey("host0.i2p"), is(equalTo(true)));
        assertThat(limited.containsKey("host1.i2p"), is(equalTo(true)));
        assertThat(limited.containsKey("host2.i2p"), is(equalTo(false)));

        // skip skips matching entries, combined with limit pages
        Properties opts2 = new Properties();
        opts2.setProperty("skip", "2");
        opts2.setProperty("limit", "2");
        Map<String, Destination> paged = ns.getEntries(opts2);
        assertThat(paged.size(), is(equalTo(2)));
        assertThat(paged.containsKey("host2.i2p"), is(equalTo(true)));
        assertThat(paged.containsKey("host3.i2p"), is(equalTo(true)));
        assertThat(paged.containsKey("host0.i2p"), is(equalTo(false)));

        // skip applies after startsWith filtering
        Properties opts3 = new Properties();
        opts3.setProperty("startsWith", "host");
        opts3.setProperty("skip", "4");
        Map<String, Destination> tail = ns.getEntries(opts3);
        assertThat(tail.size(), is(equalTo(1)));
        assertThat(tail.containsKey("host4.i2p"), is(equalTo(true)));

        // whole book is still returned without skip/limit
        assertThat(ns.getEntries().size(), is(equalTo(5)));
    }
}
