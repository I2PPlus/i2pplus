package net.i2p;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>What the router says when a second context is installed over the first one.
 *
 * <p>The site used to write "Warning - New context not replacing old one, you
 * now have a second one" to stdout and then dump a stack trace from a marker
 * exception whose message was "I did it". Neither line reached the router log,
 * so a reader looking at the log saw nothing at all, and the text that did
 * appear named neither the context that was rejected nor what happened to the
 * one already in force.
 *
 * @since 0.9.72+
 */
public class ContextRejectedLineTest {

    /** <p>The context in force for the cases below. */
    private TestContext _incumbent;

    /** <p>The global context as it was before this class ran. */
    private I2PAppContext _saved;

    /**
     * <p>Runs the cases. A context is only a holder of singletons, so each case
     * builds one directly and needs no router.
     */
    public ContextRejectedLineTest() {
    }

    /**
     * <p>Installs a fresh context as the global one so a second install has
     * something to be rejected by, and remembers what to put back afterwards.
     */
    @Before
    public void installIncumbent() {
        _saved = I2PAppContext.getCurrentContext();
        TestContext.setGlobalContext(null);
        _incumbent = new TestContext();
    }

    /** <p>Puts the global context back so the rest of the suite is unaffected. */
    @After
    public void restoreGlobalContext() {
        TestContext.setGlobalContext(_saved instanceof TestContext ? (TestContext) _saved : null);
        _incumbent = null;
    }

    /** <p>A context that was never installed anywhere. */
    private static I2PAppContext freshContext() {
        return new I2PAppContext(false, null);
    }

    /**
     * <p>Builds a record with stdout silenced, for the cases where the context whose
     * name goes in the record is constructed on the spot.
     * <p>Constructing a context installs it, and a second install is rejected with an
     * error logged on the incumbent's log manager - which writes to stdout in a test
     * JVM with no log file configured. These cases test only the record's text, so that
     * row is the test's own noise, and it lands in whatever stream a later case is
     * capturing.
     *
     * @param build the record to build, constructing whatever context it needs
     * @return what {@code build} returned, never null
     */
    private static String silenced(LineBuild build) {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        PrintStream orig = System.out;
        System.setOut(new PrintStream(sink, true));
        try {
            return build.get();
        } finally {
            System.setOut(orig);
        }
    }

    /** <p>Makes a record; lets the caller construct a context inside the expression.</p> */
    private interface LineBuild {

        /**
         * <p>Builds the record under test.
         *
         * @return the record, never null
         */
        String get();
    }

    /**
     * <p>The record names the class of the context that was rejected - the old text
     * said "a second one" and left the reader to work out which of the two
     * constructors ran.
     */
    @Test
    public void theLineNamesTheRejectedContext() {
        String line = silenced(() -> I2PAppContext.contextRejectedLine(new TestContext()));
        assertTrue(line, line.contains("Rejected: " + TestContext.class.getName()));
    }

    /**
     * <p>A null context is reported as having no context, not as the word
     * {@code null}, which reads as a bug in the record rather than the argument.
     */
    @Test
    public void aNullContextSaysThereWasNone() {
        String line = I2PAppContext.contextRejectedLine(null);
        assertTrue(line, line.contains("Rejected: no context"));
        assertFalse(line, line.contains("null"));
    }

    /**
     * <p>The record says what happens to the context that was already there - the
     * old text said "you now have a second one", which left the reader to guess
     * whether the first was replaced.
     */
    @Test
    public void theLineSaysTheFirstContextStays() {
        String line = silenced(() -> I2PAppContext.contextRejectedLine(freshContext()));
        int arrow = line.indexOf(" -> ");
        assertTrue(line, arrow > 0);
        assertTrue(line, line.substring(arrow).contains("Keeping the context already in force"));
    }

    /**
     * <p>House presentation: no square brackets, no semicolons, no {@code key=value}
     * - the brackets are the form the console log viewer parses as a hash.
     */
    @Test
    public void theLineFollowsHousePresentation() {
        String line = silenced(() -> I2PAppContext.contextRejectedLine(new TestContext()));
        assertFalse(line, line.contains("["));
        assertFalse(line, line.contains("]"));
        assertFalse(line, line.contains(";"));
        assertFalse(line, line.matches("(?s).*\\w+=\\w+.*"));
    }

    /** <p>Every emitted line fits the log budget. */
    @Test
    public void everyEmittedLineFitsTheBudget() {
        String built = silenced(() -> I2PAppContext.contextRejectedLine(new TestContext()));
        String fresh = silenced(() -> I2PAppContext.contextRejectedLine(freshContext()));
        for (String line : new String[] {built, fresh,
                                         I2PAppContext.contextRejectedLine(null)}) {
            for (String part : line.split("\n")) {
                assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
            }
        }
    }

    /**
     * <p>The second context is dropped and the first one stays in force - the
     * method reports the failure instead of leaving the caller to find out.
     */
    @Test
    public void theSecondContextIsNotInstalled() {
        I2PAppContext second = freshContext();
        assertFalse(I2PAppContext.setGlobalContext(second));
        assertSame(_incumbent, I2PAppContext.getCurrentContext());
    }

    /**
     * <p>Nothing at all reaches stdout: the record goes to the log of the context
     * still in force, and the marker exception that used to print its own
     * "I did it" trace is gone.
     *
     * @throws UnsupportedEncodingException if the JVM has no UTF-8
     */
    @Test
    public void nothingIsPrintedToStdout() throws UnsupportedEncodingException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream orig = System.out;
        System.setOut(new PrintStream(buf, true, "UTF8"));
        boolean rv;
        try {
            rv = I2PAppContext.setGlobalContext(freshContext());
        } finally {
            System.setOut(orig);
        }
        assertFalse(rv);
        assertEquals("", buf.toString("UTF8"));
    }
}
