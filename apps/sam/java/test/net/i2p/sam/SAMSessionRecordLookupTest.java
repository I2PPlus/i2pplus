package net.i2p.sam;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>How a SAM session finds the record it was registered under. The RAW,
 * DATAGRAM and STREAM constructors each read the shared sessions map two or three
 * times for the same nickname - once per superclass argument, then again for the
 * handler - so a record destroyed in between left the STREAM constructor throwing
 * a NullPointerException out of a signature whose callers only catch SAMException,
 * and a session destroyed and re-created under the same nickname in between built
 * a session out of one record's destination and another's properties.
 *
 * <p>Every case names its own nickname and removes it again, so the shared
 * database is left as it was found.
 *
 * @since 0.9.72+
 */
public class SAMSessionRecordLookupTest {

    /** <p>Counts nicknames handed out so no two cases collide in the shared map. */
    private static final AtomicInteger _SEQ = new AtomicInteger();

    /** <p>Nickname registered for the case, removed afterwards. */
    private String _nick;

    /** <p>Runs the cases; the state under test is the shared sessions database. */
    public SAMSessionRecordLookupTest() {}

    /**
     * <p>Registers one session record under a nickname of its own.
     *
     * @throws SessionsDB.ExistingIdException if the nickname is somehow taken
     * @throws SessionsDB.ExistingDestException if the fixture destination is somehow taken
     */
    @Before
    public void setUp() throws SessionsDB.ExistingIdException, SessionsDB.ExistingDestException {
        _nick = "lookup-test-" + _SEQ.incrementAndGet();
        Properties props = new Properties();
        props.setProperty("PORT", "0");
        SAMv3Handler.sSessionsHash.put(_nick, new SessionRecord("fixture-dest-" + _nick, props, null));
    }

    /** <p>Takes the fixture record back out of the shared database. */
    @After
    public void tearDown() {
        SAMv3Handler.sSessionsHash.del(_nick);
    }

    /**
     * <p>Each session type is handed the record registered under its nickname, the
     * same object every time, not a fresh lookup of it.
     *
     * @throws IOException if the RAW lookup reports the nickname is gone
     * @throws SAMException if the DATAGRAM or STREAM lookup reports the nickname is gone
     */
    @Test
    public void testRegisteredRecordIsReturned() throws IOException, SAMException {
        SessionRecord rec = SAMv3Handler.sSessionsHash.get(_nick);
        assertNotNull("the fixture record was not registered", rec);
        assertSame("RAW", rec, SAMv3RawSession.getRec(_nick));
        assertSame("DATAGRAM", rec, SAMv3DatagramSession.getRec(_nick));
        assertSame("STREAM", rec, SAMv3StreamSession.getRec(_nick));
    }

    /**
     * <p>A nickname that is not registered is a checked failure for RAW - the form
     * its constructor declares.
     *
     * @throws IOException if the lookup returns instead of throwing
     */
    @Test
    public void testMissingRecordIsCheckedForRaw() throws IOException {
        try {
            SAMv3RawSession.getRec("no-such-nickname");
            fail("a missing record must not be returned");
        } catch (InterruptedIOException expected) {
            // what the constructor declares
        }
    }

    /**
     * <p>A nickname that is not registered is a SAMException for DATAGRAM and for
     * STREAM. The STREAM constructor used to dereference the missing record and
     * throw a NullPointerException, which its callers' SAMException handlers let
     * escape the connection.
     *
     * @throws SAMException never - the exception this case expects instead
     */
    @Test
    public void testMissingRecordIsCheckedForDatagramAndStream() throws SAMException {
        try {
            SAMv3DatagramSession.getRec("no-such-nickname");
            fail("a missing record must not be returned for DATAGRAM");
        } catch (SAMException expected) {
            // what the constructor declares
        }
        try {
            SAMv3StreamSession.getRec("no-such-nickname");
            fail("a missing record must not be returned for STREAM");
        } catch (SAMException expected) {
            // what the constructor declares, and not a NullPointerException
        }
    }

    /**
     * <p>A destroyed record is not admitted by a later lookup of the same nickname -
     * the sessions map is read at the moment of construction, not cached.
     *
     * @throws SessionsDB.ExistingIdException if the nickname is somehow taken again
     * @throws SessionsDB.ExistingDestException if the fixture destination is taken again
     * @throws SAMException if the DATAGRAM lookup reports the removed nickname as live
     */
    @Test
    public void testDestroyedRecordIsNotAdmitted()
            throws SessionsDB.ExistingIdException, SessionsDB.ExistingDestException, SAMException {
        SAMv3Handler.sSessionsHash.del(_nick);
        try {
            SAMv3DatagramSession.getRec(_nick);
            fail("a destroyed record must not be found");
        } catch (SAMException expected) {
            // the caller reports the session as gone rather than building half of one
        }
    }
}
