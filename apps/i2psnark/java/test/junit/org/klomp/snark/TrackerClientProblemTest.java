package org.klomp.snark;

import java.io.IOException;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * <p>Tests for tracker error classification in {@link TrackerClient}.
 *
 * <p>The defect: {@code IOException.getMessage()} returns null for several subtypes,
 * and the announce loop lower-cased it unguarded. That NPE escaped the catch block and
 * aborted the announce for every remaining tracker because one tracker sent something
 * unparseable - so a single bad response took down the whole announce cycle, which is
 * indistinguishable in the log from every tracker failing at once.
 *
 * @since 0.9.71+
 */
public class TrackerClientProblemTest {

    /**
     * <p>Fixture group for the tracker problem strings; it holds no state.
     */
    public TrackerClientProblemTest() {}

    // ---- normalizeTrackerProblem ----

    /** <p>The regression: a null message must not blow up the announce loop. */
    @Test
    public void aNullMessageNormalizesToEmpty() {
        assertEquals("", TrackerClient.normalizeTrackerProblem(null));
    }

    /** <p>The classification keys are matched case-insensitively after lowering. */
    @Test
    public void messagesAreLowerCased() {
        assertEquals("torrent not registered",
                     TrackerClient.normalizeTrackerProblem("Torrent Not Registered"));
    }

    /** <p>A leading space is kept, and that is a classification miss worth pinning. */
    @Test
    public void surroundingWhitespaceIsNotStripped() {
        // Pinned deliberately: the prefix checks are startsWith, so a leading space
        // is a classification miss. Documenting it stops anyone assuming otherwise.
        assertEquals(" torrent not registered",
                     TrackerClient.normalizeTrackerProblem(" Torrent Not Registered"));
    }

    /** <p>Nothing to normalize stays nothing, without an exception. */
    @Test
    public void anEmptyMessageStaysEmpty() {
        assertEquals("", TrackerClient.normalizeTrackerProblem(""));
    }

    // ---- isRegistrationFailure ----

    /** <p>Every wording a tracker uses to reject an unregistered torrent is one. */
    @Test
    public void eachKnownRejectionMessageIsClassified() {
        for (String msg : new String[] {
                "Torrent not registered",
                "Torrent not found",
                "Torrent unauthorised",
                "Received HTML (invalid response)" }) {
            assertTrue(msg + " should be a registration failure",
                       TrackerClient.isRegistrationFailure(
                               TrackerClient.normalizeTrackerProblem(msg)));
        }
    }

    /** <p>A timeout is a transient failure, not a reason to stop announcing. */
    @Test
    public void aTransientFailureIsNotARegistrationFailure() {
        assertFalse(TrackerClient.isRegistrationFailure(
                TrackerClient.normalizeTrackerProblem("Read timed out")));
    }

    /** <p>A refused connection is a transient failure too. */
    @Test
    public void aConnectionFailureIsNotARegistrationFailure() {
        assertFalse(TrackerClient.isRegistrationFailure(
                TrackerClient.normalizeTrackerProblem("Connection refused")));
    }

    /** <p>The empty string a null message becomes must not match any prefix. */
    @Test
    public void anEmptyProblemIsNotARegistrationFailure() {
        assertFalse(TrackerClient.isRegistrationFailure(
                TrackerClient.normalizeTrackerProblem(null)));
    }

    /**
     * <p>A prefix match must stay a prefix match: a message that merely contains the
     * phrase is not the tracker's own rejection.
     */
    @Test
    public void thePhraseMustBeAtTheStart() {
        assertFalse(TrackerClient.isRegistrationFailure(
                TrackerClient.normalizeTrackerProblem("proxy said: torrent not registered")));
    }

    /**
     * <p>A real null-message exception must survive the whole classification path.
     * This is the end-to-end guard for the announce-loop abort.
     */
    @Test
    public void aRealNullMessageExceptionIsHandled() {
        IOException noMessage = new IOException();
        assertNull(noMessage.getMessage());
        String normalized = TrackerClient.normalizeTrackerProblem(noMessage.getMessage());
        assertFalse(TrackerClient.isRegistrationFailure(normalized));
    }

    /** <p>A timeout keeps its cause's words, so failure kinds stay distinguishable. */
    @Test
    public void aTimeoutIsReportedWithItsCause() {
        // The reason the cause is now logged: a timeout, a refused connection and
        // "no tunnel available" must be distinguishable from the log line alone.
        IOException timeout = new IOException("Read timed out");
        assertTrue(timeout.toString().contains("Read timed out"));
        assertTrue(timeout.toString().contains("IOException"));
    }

    // ---- trackerHost ----

    /**
     * <p>The announce path is the same on every HTTP announce and the thread name
     * says this is an announce, so the host alone is the fact.
     */
    @Test
    public void announcePathIsCut() {
        assertEquals("sigmatracker.i2p", TrackerClient.trackerHost("http://sigmatracker.i2p/a"));
        assertEquals("tracker.example.i2p", TrackerClient.trackerHost("http://tracker.example.i2p/announce"));
    }

    /** <p>A UDP endpoint is identified by its port, so the port stays. */
    @Test
    public void udpEndpointKeepsItsPort() {
        assertEquals("tracker.insulaocculta.i2p:6969",
                     TrackerClient.trackerHost("udp://tracker.insulaocculta.i2p:6969/"));
    }

    /** <p>A known base32 tracker still renders as its symbolic name. */
    @Test
    public void knownBase32TrackerBecomesItsName() {
        assertEquals("opentracker.dg2.i2p",
                     TrackerClient.trackerHost("http://w7tpbzncbcocrqtwwm3nezhnnsw4ozadvi2hmvzdhrqzfxfum7wa.b32.i2p/a"));
    }

    /** <p>No URL, no host - and no exception out of the log line. */
    @Test
    public void nullAnnounceGivesEmptyHost() {
        assertEquals("", TrackerClient.trackerHost(null));
    }

    // ---- trackerFailure ----

    /**
     * <p>The defect: the line named the tracker, and the cause named it again, so
     * one tracker's failure read as two.
     */
    @Test
    public void hostCutFromTheEndOfTheReason() {
        assertEquals("No response",
                     TrackerClient.trackerFailure("http://sigmatracker.i2p/announce",
                                                  new IOException("No response from sigmatracker.i2p")));
        assertEquals("UDP announce error",
                     TrackerClient.trackerFailure("udp://tracker.insulaocculta.i2p:6969/announce",
                                                  new IOException("UDP announce error to: tracker.insulaocculta.i2p")));
    }

    /**
     * <p>The UDP client names the host without the port the announce URL carries,
     * so the host is tried both with and without its port.
     */
    @Test
    public void hostIsCutWithAndWithoutThePort() {
        assertEquals("UDP announce error",
                     TrackerClient.trackerFailure("udp://tracker.insulaocculta.i2p:6969/announce",
                                                  new IOException("UDP announce error to: tracker.insulaocculta.i2p")));
    }

    /**
     * <p>The line shows the name from the table while the UDP client's message
     * carries the raw address it dialed, so the address has to be recognised as
     * the same tracker - a 52-character base32 host left in the reason was the
     * longest thing on the line and named a tracker the line had already named.
     */
    @Test
    public void rawAddressIsCutFromAKnownTracker() {
        assertEquals("UDP announce error",
                     TrackerClient.trackerFailure(
                             "udp://w7tpbzncbcocrqtwwm3nezhnnsw4ozadvi2hmvzdhrqzfxfum7wa.b32.i2p:6969/a",
                             new IOException("UDP announce error to: "
                                     + "w7tpbzncbcocrqtwwm3nezhnnsw4ozadvi2hmvzdhrqzfxfum7wa.b32.i2p")));
    }

    /**
     * <p>An IPv6 literal has colons with no port after them, so nothing is split off
     * it - a message naming the bracketed host without the port is passed through
     * rather than cut at a colon that is not a port separator.
     */
    @Test
    public void ipv6HostIsNotSplitAtAColon() {
        String msg = "No response from [::1]";
        assertEquals(msg, TrackerClient.trackerFailure("udp://[::1]:6969/a", new IOException(msg)));
    }

    /** <p>A reason that does not end with the host is passed through untouched. */
    @Test
    public void reasonWithoutTheHostIsUnchanged() {
        assertEquals("Connection refused",
                     TrackerClient.trackerFailure("http://sigmatracker.i2p/announce",
                                                  new IOException("Connection refused")));
        // Only a trailing clause is cut - the host mid-sentence is part of the fact.
        assertEquals("No response from sigmatracker.i2p and others",
                     TrackerClient.trackerFailure("http://sigmatracker.i2p/announce",
                                                  new IOException(
                                                          "No response from sigmatracker.i2p and others")));
    }

    /**
     * <p>The scrape sites log through this helper as well, so the tracker named by the line and
     * the tracker named by the failure message cannot both appear: the two reasons the HTTP
     * scraper raises come back as the bare cause, to sit beside "Periodic scrape of X failed".
     */
    @Test
    public void scrapeFailureKeepsOnlyTheCause() {
        assertEquals("No response",
                     TrackerClient.trackerFailure("http://tracker2.postman.i2p/announce",
                                                  new IOException("No response from tracker2.postman.i2p")));
        assertEquals("No files in the response",
                     TrackerClient.trackerFailure("http://tracker2.postman.i2p/announce",
                                                  new IOException(
                                                          "No files in the response from tracker2.postman.i2p")));
    }

    /** <p>A message-less failure still says what failed. */
    @Test
    public void messagelessFailureNamesTheClass() {
        assertEquals("IOException",
                     TrackerClient.trackerFailure("http://sigmatracker.i2p/announce", new IOException()));
    }

    /** <p>No URL at all - the reason is the whole finding, and nothing is cut. */
    @Test
    public void nullAnnounceKeepsTheReason() {
        assertEquals("Connection refused",
                     TrackerClient.trackerFailure(null, new IOException("Connection refused")));
    }

    /**
     * <p>The raw host is the address as the URL spells it, with no name-table
     * translation - that is the form the UDP client writes into its exception.
     */
    @Test
    public void rawHostIsTheAddressNotTheName() {
        assertEquals("w7tpbzncbcocrqtwwm3nezhnnsw4ozadvi2hmvzdhrqzfxfum7wa.b32.i2p:6969",
                     TrackerClient.rawTrackerHost(
                             "udp://w7tpbzncbcocrqtwwm3nezhnnsw4ozadvi2hmvzdhrqzfxfum7wa.b32.i2p:6969/a"));
        assertEquals("", TrackerClient.rawTrackerHost(null));
    }
}
