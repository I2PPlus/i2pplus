package net.i2p.router.peermanager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

import net.i2p.data.Hash;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>Pins the round trip of the per-peer NetDb counters through the profile
 * file: what {@link DBHistory#store(java.io.OutputStream, boolean)} writes must
 * be readable by {@link DBHistory#load(Properties)}, under the exact key names
 * the loader asks for.
 *
 * <p>The two sides had drifted - the counters were emitted as comment lines only,
 * so no profile file carried them, and the gate in
 * {@link ProfilePersistenceHelper} that decides whether to load the NetDb block
 * at all read four of those missing keys and saw zero. A live router's 17,178
 * profile files held 14,297 rate blocks and not one counter line, so every
 * restart discarded the NetDb reputation of every peer.
 *
 * @since 0.9.72+
 */
public class DBHistoryPersistenceTest {

    private RouterContext _ctx;
    private String _group;

    /** <p>The text of the last write, for the assertions that check line shape. */
    private String _written;

    @Before
    public void setUp() {
        // An isolated context keeps this test's rate data out of the
        // network-wide "peer.failedLookupRate" statistic used by peer selection.
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        _group = "dbHistoryPersistenceTest-" + getClass().getSimpleName() + "-" +
                 Hash.create(new byte[Hash.HASH_LENGTH]).toBase64();
    }

    @After
    public void tearDown() {
        if (_ctx != null && _group != null) {
            _ctx.statManager().removeRateStat("dbHistory.failedLookupRate." + _group);
            _ctx.statManager().removeRateStat("dbHistory.invalidReplyRate." + _group);
        }
    }

    /**
     * <p>A history with every counter and timestamp set by its own mutators, the
     * way the NetDb message handlers set them.
     *
     * @return a fresh history holding one of each outcome
     */
    private DBHistory populated() {
        DBHistory hist = new DBHistory(_ctx, _group);
        hist.lookupSuccessful();
        hist.lookupSuccessful();
        hist.lookupFailed();
        hist.storeSuccessful();
        hist.storeFailed();
        hist.unpromptedStoreReceived(true);
        hist.unpromptedStoreReceived(true);
        hist.unpromptedStoreReceived(false);
        return hist;
    }

    /**
     * <p>Writes a history out and reads the bytes back as properties, the way
     * the profile loader does.
     *
     * @param hist the history to write
     * @param addComments true for the human-readable dump, false for the file the
     *                    router reads on startup
     * @return the properties parsed out of what was written, never null
     */
    private Properties roundTrip(DBHistory hist, boolean addComments) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            hist.store(out, addComments);
            String text = out.toString(StandardCharsets.UTF_8.name());
            Properties props = new Properties();
            props.load(new InputStreamReader(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)),
                                             StandardCharsets.UTF_8));
            // stash the text for the assertions that need the raw lines
            _written = text;
            return props;
        } catch (IOException ioe) {
            fail("profile write failed: " + ioe);
            return new Properties();
        }
    }

    /** <p>Every counter and timestamp survives a store and a load. */
    @Test
    public void testCountersSurviveTheRoundTrip() {
        DBHistory hist = populated();
        Properties props = roundTrip(hist, false);
        DBHistory back = new DBHistory(_ctx, _group + "-loaded");
        back.load(props);
        assertEquals("successful lookups", hist.getSuccessfulLookups(), back.getSuccessfulLookups());
        assertEquals("failed lookups", hist.getFailedLookups(), back.getFailedLookups());
        assertEquals("unprompted stores of new data",
                     hist.getUnpromptedDbStoreNew(), back.getUnpromptedDbStoreNew());
        assertEquals("unprompted stores of known data",
                     hist.getUnpromptedDbStoreOld(), back.getUnpromptedDbStoreOld());
        assertEquals("last lookup successful",
                     hist.getLastLookupSuccessful(), back.getLastLookupSuccessful());
        assertEquals("last lookup failed", hist.getLastLookupFailed(), back.getLastLookupFailed());
        assertEquals("last store successful", hist.getLastStoreSuccessful(), back.getLastStoreSuccessful());
        assertEquals("last store failed", hist.getLastStoreFailed(), back.getLastStoreFailed());
    }

    /**
     * <p>The written keys are exactly the ones the loader asks for. This is the
     * drift that made the whole block dead: the writer emitted bare names as
     * comments, the reader asked for {@code dbHistory.} prefixed properties.
     */
    @Test
    public void testWrittenKeysMatchTheLoader() {
        roundTrip(populated(), false);
        String[] keys = {"lastLookupFailed", "lastLookupSuccessful", "lastStoreFailed", "lastStoreSuccessful",
                         "unpromptedDbStoreNew", "unpromptedDbStoreOld", "failedLookups", "successfulLookups"};
        for (String key : keys) {
            assertTrue("missing property line for " + key, _written.contains(DBHistory.PROP_PREFIX + key + '='));
        }
    }

    /**
     * <p>The four timestamps the profile loader gates on are present, because
     * they decide whether any of the NetDb block - the two rates, the
     * introduction times and the response times - is read back at all.
     */
    @Test
    public void testTheLoadGateSeesTheTimestamps() {
        Properties props = roundTrip(populated(), false);
        String[] gate = {"lastLookupSuccessful", "lastLookupFailed", "lastStoreSuccessful", "lastStoreFailed"};
        for (String key : gate) {
            assertNotNull("gate key " + key + " is absent, so the NetDb block is never loaded",
                          props.getProperty(DBHistory.PROP_PREFIX + key));
        }
    }

    /** <p>An untouched history writes no counter lines at all. */
    @Test
    public void testZeroCountersAreNotWritten() {
        roundTrip(new DBHistory(_ctx, _group), false);
        String[] keys = {"lastLookupFailed", "lastLookupSuccessful", "lastStoreFailed", "lastStoreSuccessful",
                         "unpromptedDbStoreNew", "unpromptedDbStoreOld", "failedLookups", "successfulLookups"};
        for (String key : keys) {
            assertFalse("a zero was written for " + key, _written.contains(DBHistory.PROP_PREFIX + key + '='));
        }
    }

    /**
     * <p>The human-readable dump keeps its description lines and carries no
     * property lines, so the profile dump page is unchanged and a dump cannot be
     * mistaken for a file the router would read.
     */
    @Test
    public void testCommentFormStaysAComment() {
        roundTrip(populated(), true);
        assertTrue("the dump lost its description of the unprompted stores",
                   _written.contains("# Number of times peer sent us something unrequested"));
        assertFalse("the dump wrote a property line",
                    _written.contains(DBHistory.PROP_PREFIX + "unpromptedDbStoreNew="));
    }

    /** <p>A profile file from before the fix loads as zeros rather than failing. */
    @Test
    public void testAnOldProfileLoadsAsZeros() {
        DBHistory back = new DBHistory(_ctx, _group + "-old");
        back.load(new Properties());
        assertEquals(0, back.getUnpromptedDbStoreNew());
        assertEquals(0, back.getUnpromptedDbStoreOld());
        assertEquals(0, back.getLastLookupSuccessful());
        assertEquals(0, back.getLastStoreFailed());
    }
}
