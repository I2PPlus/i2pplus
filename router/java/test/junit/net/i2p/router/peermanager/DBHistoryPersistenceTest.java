package net.i2p.router.peermanager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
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

    /** <p>Builds an isolated context per test; the class holds no static state. */
    public DBHistoryPersistenceTest() {}

    private RouterContext _ctx;
    private String _group;

    /** <p>The text of the last write, for the assertions that check line shape. */
    private String _written;

    /** <p>An isolated context, so this test's rates stay out of the peer-selection stats. */
    @Before
    public void setUp() {
        // An isolated context keeps this test's rate data out of the
        // network-wide "peer.failedLookupRate" statistic used by peer selection.
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        _group = "dbHistoryPersistenceTest-" + getClass().getSimpleName() + "-" +
                 Hash.create(new byte[Hash.HASH_LENGTH]).toBase64();
    }

    /** <p>Drops this test's two rate statistics so its events do not reach a later test. */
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
     * <p>The four timestamps {@link DBHistory#load(Properties)} reads are present in a
     * full block, under the names the loader asks for. They used to be the load gate's
     * only test as well, which is where the block went missing: a profile with counters
     * and no timestamp was read and thrown away.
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

    /**
     * <p>The load gate accepts a profile whose only NetDb record is the counters - the
     * shape a peer leaves when all it ever did was push stores at us, because
     * {@link DBHistory#unpromptedStoreReceived(boolean)} stamps no timestamp. 26 of the
     * 573 profiles written after the 2026-12-16 restart had that shape, and the gate read
     * four absent timestamps and dropped their counters, both rates, the introduction
     * times and the response times with them.
     */
    @Test
    public void testTheGateAcceptsACounterOnlyHistory() {
        DBHistory hist = new DBHistory(_ctx, _group);
        hist.unpromptedStoreReceived(true);
        hist.unpromptedStoreReceived(false);
        Properties props = roundTrip(hist, false);
        assertNull("a timestamp was written, so this no longer pins the counter-only shape",
                   props.getProperty(DBHistory.PROP_PREFIX + "lastLookupFailed"));
        assertTrue("the gate still ignores a counter-only history",
                   ProfilePersistenceHelper.hasDBHistory(props));
        DBHistory back = new DBHistory(_ctx, _group + "-back");
        back.load(props);
        assertEquals(1, back.getUnpromptedDbStoreNew());
        assertEquals(1, back.getUnpromptedDbStoreOld());
    }

    /** <p>A rate block on its own is NetDb history, so the gate opens for it. */
    @Test
    public void testTheGateAcceptsARateBlockAlone() {
        Properties props = new Properties();
        props.setProperty(DBHistory.PROP_PREFIX + "failedLookupRate.60m.period", "3600000");
        assertTrue(ProfilePersistenceHelper.hasDBHistory(props));
    }

    /**
     * <p>The introduction and response-time blocks are loaded inside the same gate, so a
     * profile carrying only one of them has to open it too.
     */
    @Test
    public void testTheGateAcceptsAnIntroductionOrResponseBlock() {
        Properties intro = new Properties();
        intro.setProperty("dbIntroduction.60m.period", "3600000");
        assertTrue(ProfilePersistenceHelper.hasDBHistory(intro));
        Properties response = new Properties();
        response.setProperty("dbResponseTime.60m.period", "3600000");
        assertTrue(ProfilePersistenceHelper.hasDBHistory(response));
    }

    /**
     * <p>A profile with no NetDb block at all stays unexpanded - the point of the gate is
     * to keep the in-memory profiles small for the thousands of peers we have never
     * searched or stored through. A key that merely begins with the word is not a block.
     */
    @Test
    public void testTheGateSkipsAProfileWithNoNetDbBlock() {
        Properties props = new Properties();
        props.setProperty("caps", "K");
        props.setProperty("integrationBonus", "1000");
        props.setProperty("dbHistory", "not a block");
        props.setProperty("dbHistoryless", "not a block either");
        assertFalse(ProfilePersistenceHelper.hasDBHistory(props));
        assertFalse(ProfilePersistenceHelper.hasDBHistory(new Properties()));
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
