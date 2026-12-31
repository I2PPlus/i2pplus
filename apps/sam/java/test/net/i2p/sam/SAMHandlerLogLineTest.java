package net.i2p.sam;

import static org.junit.Assert.*;

import java.io.ByteArrayOutputStream;

import org.junit.Test;

import net.i2p.crypto.SigType;
import net.i2p.data.Base64;
import net.i2p.data.Destination;

/**
 * <p>Pins what a SAM command or reply looks like once it is turned into a log
 * line, and which replies are treated as failures worth a warn row.
 *
 * <p>A DEST REPLY is the longest thing a SAM session writes: the base64
 * destination is 516 characters and the private key beside it is longer still,
 * so the row used to run past 1,500 characters, and half of it was the secret
 * key of a destination the router had just made. The log is readable by anyone
 * with console access, so a key never belongs in it; a destination is worth
 * keeping, but only in the short base32 form every other log line in the router
 * uses for one.
 *
 * @since 0.9.72+
 */
public class SAMHandlerLogLineTest {

    /** <p>A base64 body of the given length, the shape a value too long to log has. */
    private static String b64(int length) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        StringBuilder buf = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            buf.append(alphabet.charAt(i % alphabet.length()));
        }
        return buf.toString();
    }

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for
     * each one; the helpers are static and carry nothing.
     */
    public SAMHandlerLogLineTest() {}

    /**
     * <p>The private key of a DEST REPLY is not written at all: only its length
     * is, so a reader can still see a key was sent, and nothing of the key.
     */
    @Test
    public void thePrivateKeyIsNotWritten() {
        String priv = b64(663);
        String out = SAMHandler.loggable("DEST REPLY PUB=" + b64(391) + " PRIV=" + priv + "\n");
        assertFalse(out.contains(priv));
        assertTrue(out.contains("Private: <not logged, " + priv.length() + " characters>"));
    }

    /**
     * <p>A key parameter is recognised whatever case it arrives in, so a reply
     * written by any SAM version still hides the key.
     */
    @Test
    public void aKeyIsHiddenInAnyCase() {
        String priv = b64(400);
        String out = SAMHandler.loggable("DEST REPLY priv=" + priv);
        assertFalse(out.contains(priv));
        assertTrue(out.startsWith("DEST REPLY * Private: <not logged, "));
    }

    /**
     * <p>A full base64 destination becomes the destination's short base32 hash
     * in brackets, the form the console links to the destination.
     */
    @Test
    public void aDestinationIsShownByItsShortHash() throws Exception {
        ByteArrayOutputStream priv = new ByteArrayOutputStream(663);
        ByteArrayOutputStream pub = new ByteArrayOutputStream(391);
        SAMUtils.genRandomKey(priv, pub, SigType.DSA_SHA1);
        String pubB64 = Base64.encode(pub.toByteArray());
        String label = "[" + new Destination(pubB64).calculateHash().toShortBase32() + "]";
        assertEquals(8, label.length() - 2);
        String out = SAMHandler.loggable("SESSION STATUS RESULT=OK DESTINATION=" + pubB64);
        assertEquals("SESSION STATUS * Result: OK * Destination: " + label, out);
    }

    /**
     * <p>The SAM v3 reply has no {@code KEY=VALUE} shape at all: it is
     * {@code <destination>: =}. The destination arrives as a bare word, so it is
     * shortened the same way a parameter value is, and the {@code =} - v3's marker
     * for "no error" - is written as the result it is.
     */
    @Test
    public void aV3ReplyNamesTheDestinationBriefly() throws Exception {
        ByteArrayOutputStream priv = new ByteArrayOutputStream(663);
        ByteArrayOutputStream pub = new ByteArrayOutputStream(391);
        SAMUtils.genRandomKey(priv, pub, SigType.DSA_SHA1);
        String pubB64 = Base64.encode(pub.toByteArray());
        String label = "[" + new Destination(pubB64).calculateHash().toShortBase32() + "]";
        String out = SAMHandler.loggable(pubB64 + ": =", 30);
        assertEquals(label + ": * Result: OK", out);
        assertFalse("the base64 destination is not repeated", out.contains(pubB64));
        assertFalse("one line", out.contains("\n"));
    }

    /**
     * <p>A bare word too long to be a destination - a client that sent the same
     * chunk four times over - keeps its ends, and the row still fits one line.
     */
    @Test
    public void aLongBareWordKeepsItsEnds() {
        String junk = b64(522);
        String out = SAMHandler.loggable(junk + ": =", 30);
        String head = junk.substring(0, 8);
        String tail = junk.substring(junk.length() - 8);
        assertEquals(head + "..." + tail + ": * Result: OK", out);
        assertFalse("one line", out.contains("\n"));
        assertTrue("was " + out.length(), out.length() < 40);
    }

    /**
     * <p>A short bare word is written as it was sent - the shortening is only for
     * text too long to read, not for a command's words.
     */
    @Test
    public void shortWordsAreLeftAlone() {
        assertEquals("PING", SAMHandler.shortenWord("PING"));
        assertEquals("DEST:", SAMHandler.shortenWord("DEST:"));
        assertEquals("=", SAMHandler.shortenWord("="));
    }

    /**
     * <p>The whole DEST REPLY fits on one line, where it used to run past 1,500
     * characters, and the trailing newline of the wire text is not carried into
     * the row.
     */
    @Test
    public void theReplyFitsOneLine() {
        String out = SAMHandler.loggable("DEST REPLY PUB=" + b64(391) + " PRIV=" + b64(663) + "\n");
        assertTrue("was " + out.length(), out.length() < 100);
        assertFalse("no trailing newline in the row", out.endsWith("\n"));
    }

    /**
     * <p>A short reply is written in full, with its parameters as key: value
     * segments - including a quoted message with spaces in it, which stays one
     * value rather than being split at its spaces.
     */
    @Test
    public void aShortReplyIsWrittenWhole() {
        assertEquals("SESSION STATUS * Result: OK",
                     SAMHandler.loggable("SESSION STATUS RESULT=OK\n"));
        String reason = "Connection failed: No LeaseSet for destination";
        assertEquals("STREAM STATUS * Result: CANT_REACH_PEER * Message: " + reason,
                     SAMHandler.loggable("STREAM STATUS RESULT=CANT_REACH_PEER " +
                                         "MESSAGE=\"" + reason + '"'));
        assertEquals("HELLO REPLY * Result: I2P * FAIL * Reason: not 'HELLO VERSION'",
                     SAMHandler.loggable("HELLO REPLY RESULT=I2P FAIL " +
                                         "reason=\"not 'HELLO VERSION'\""));
    }

    /**
     * <p>A command line is rendered the same way as a reply, so the error row
     * for a command that threw names the command without its 516-character
     * destination.
     */
    @Test
    public void aCommandIsRenderedToo() {
        String val = b64(80);
        assertEquals("SESSION CREATE * Style: i2ptunnel * Name: ME * Destination: " +
                     val.substring(0, 8) + "..." + val.substring(val.length() - 8),
                     SAMHandler.loggable("SESSION CREATE STYLE=i2ptunnel NAME=ME " +
                                         "DESTINATION=" + val));
    }

    /**
     * <p>The threshold is the length of the value, not of the line: a value at
     * the limit stays whole and one character more keeps only its ends.
     */
    @Test
    public void theThresholdIsTheValueLength() {
        String prefix = "SESSION STATUS MESSAGE=";
        StringBuilder buf = new StringBuilder(prefix);
        for (int i = 0; i < 60; i++) {
            buf.append('x');
        }
        String atLimit = buf.toString();
        assertEquals("SESSION STATUS * Message: " + atLimit.substring(prefix.length()),
                     SAMHandler.loggable(atLimit));
        String over = atLimit + "y";
        assertEquals("SESSION STATUS * Message: xxxxxxxx...xxxxxxxy", SAMHandler.loggable(over));
    }

    /**
     * <p>A reply whose message would push the row past the house limit puts that
     * segment on a continuation line, counting the words the caller wrote first.
     */
    @Test
    public void aLongReplyWrapsOnce() {
        String reason = "Connection failed: No LeaseSet for destination";
        String lead = "Reply to 127.0.0.1:56789 -> ";
        String row = lead + SAMHandler.loggable("STREAM STATUS RESULT=CANT_REACH_PEER " +
                                                "MESSAGE=\"" + reason + '"', lead.length());
        assertEquals(lead + "STREAM STATUS * Result: CANT_REACH_PEER\n* Message: " + reason, row);
        for (String l : row.split("\n")) {
            assertTrue("was " + l.length() + " characters", l.length() <= 100);
        }
    }

    /**
     * <p>A reply that reports a result the client acts on is a failure; success,
     * a partial success, and the two ends of a session closing by request are
     * not.
     */
    @Test
    public void onlyAFailureIsAWarning() {
        assertNull(SAMHandler.errorStatus("SESSION STATUS RESULT=OK"));
        assertNull(SAMHandler.errorStatus("STREAM STATUS RESULT=PARTIAL_SUCCESS"));
        assertNull(SAMHandler.errorStatus("SESSION STATUS RESULT=CLOSING"));
        assertNull(SAMHandler.errorStatus("SESSION STATUS RESULT=QUIT"));
        // PING REPLY and HELLO REPLY carry no result at all
        assertNull(SAMHandler.errorStatus("PING REPLY"));
        assertNull(SAMHandler.errorStatus("HELLO REPLY 0.6"));
        // the wire text ends with a newline, which is not part of the result
        assertNull(SAMHandler.errorStatus("SESSION STATUS RESULT=OK\n"));
        assertEquals("CANT_REACH_PEER",
                     SAMHandler.errorStatus("STREAM STATUS RESULT=CANT_REACH_PEER MESSAGE=\"x\""));
        assertEquals("I2P_ERROR", SAMHandler.errorStatus("SESSION STATUS RESULT=I2P_ERROR"));
        assertEquals("I2P", SAMHandler.errorStatus("HELLO REPLY RESULT=I2P FAIL reason=\"nope\""));
    }

    /**
     * <p>The password of an AUTH ADD is not written either. It is short, so the
     * length-based shortening above never reaches it, and a command line that
     * threw used to put the account password in the log at ERROR.
     */
    @Test
    public void thePasswordIsNotWritten() {
        String out = SAMHandler.loggable("AUTH ADD USER=postman PASSWORD=hunter2\n");
        assertFalse(out, out.contains("hunter2"));
        assertTrue(out, out.contains("Password: <not logged, 7 characters>"));
        // the account is the actor, and naming it is what makes the row useful
        assertTrue(out, out.contains("User: postman"));
    }

    /**
     * <p>A SECRET is hidden by the same rule, whatever case the parameter name
     * arrives in.
     */
    @Test
    public void aSecretIsNotWritten() {
        String out = SAMHandler.loggable("SESSION OPEN NAME=x secret=\"s3cr3t value\"\n");
        assertFalse(out, out.contains("s3cr3t"));
        // the quotes are not part of the value, so the length is the value's own
        assertTrue(out, out.contains("Secret: <not logged, 12 characters>"));
    }

}
