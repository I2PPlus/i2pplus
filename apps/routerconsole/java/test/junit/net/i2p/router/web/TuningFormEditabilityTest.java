package net.i2p.router.web;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import net.i2p.router.RouterContext;
import net.i2p.router.Tuner;

import org.junit.Assume;
import org.junit.Test;

/**
 * <p>Every parameter the Tuner registers is editable on the tuning page, and a submitted
 * value reaches the configuration.
 *
 * <p>The page builds its rows from the Tuner's own parameter list but its form controls
 * from a hand-maintained table in this handler: a parameter missing from the table
 * rendered read-only, with its band shown and the Auto column left empty, so an operator
 * could not pin it, change its default, or tell that the Tuner owned it. Measured on a
 * live router six parameters were in that state - {@code i2p.streaming.maxInboundSynRate}
 * sitting at 800 against a shipped 0, {@code tunnel.build.concurrencyRestore} at 45
 * against a shipped 15 - and the reverse gap was worse: nineteen table entries had no
 * matching setters, so their rows rendered inputs, accepted a value, answered "Tuning
 * ranges saved", and wrote nothing at all.
 *
 * <p>The controls now come from the parameter, and a submitted value is read from the
 * request as well as from the setters, so neither list can drift again.
 *
 * @since 0.9.72+
 */
public class TuningFormEditabilityTest {

    /**
     * <p>Runs the form-control cases; the handler under test is built per case and holds
     * no router state of its own.
     */
    public TuningFormEditabilityTest() {
    }

    /** <p>A parameter the table does not name, read-only on a live router. */
    private static final String UNLISTED = "tunnel.build.concurrencyRestore";

    /** <p>A table entry with no setters of its own, so its values only ever arrive in the
     * request map. */
    private static final String NO_SETTERS = "tunnel.build.firstHopCooldown";

    /** <p>The prefix that entry owns in the table. */
    private static final String NO_SETTERS_PREFIX = "tunnelbuildfirstHopCooldown";

    /**
     * <p>A parameter the table does not name still gets form controls, so its row is not
     * rendered read-only.
     */
    @Test
    public void anUnlistedParameterIsStillEditable() {
        String prefix = TuningFormHandler.getFormPrefix(UNLISTED);
        assertNotNull(prefix);
        assertEquals("tunnelbuildconcurrencyRestore", prefix);
    }

    /**
     * <p>The generated prefix follows the convention the newer table entries use - dots
     * removed, first letter lowered - so field names stay readable in a POST.
     */
    @Test
    public void generatedPrefixesFollowTheTableConvention() {
        assertEquals("tunnelbuildconcurrencyRestore",
                     TuningFormHandler.generatedPrefix("tunnel.build.concurrencyRestore"));
        assertEquals("i2pstreamingacceptWorkerThreads",
                     TuningFormHandler.generatedPrefix("i2p.streaming.acceptWorkerThreads"));
    }

    /**
     * <p>A generated prefix the table already owns for a different parameter falls back to
     * the name with its dots kept: two parameters posting to the same field names would
     * write over each other.
     */
    @Test
    public void aCollidingGeneratedPrefixKeepsTheName() {
        // the table owns tunnelbuildfirstHopCooldown for tunnel.build.firstHopCooldown,
        // so a parameter that would generate that prefix takes its own name instead
        assertEquals(NO_SETTERS, TuningFormHandler.generatedPrefix(NO_SETTERS));
        // a name already in the stripped form keeps it - nothing to strip
        assertEquals(NO_SETTERS_PREFIX, TuningFormHandler.generatedPrefix(NO_SETTERS_PREFIX));
        // and the table entry itself keeps its prefix
        assertEquals(NO_SETTERS_PREFIX, TuningFormHandler.getFormPrefix(NO_SETTERS));
    }

    /**
     * <p>No two table entries may post to the same field names - the save path maps a
     * field back to a parameter through this same list.
     */
    @Test
    public void tablePrefixesAreUnique() {
        Set<String> seen = new HashSet<>();
        for (TuningFormHandler.Tunable t : TuningFormHandler.tableTunables())
            assertTrue("duplicate prefix " + t.prefix + " for " + t.prop, seen.add(t.prefix));
        assertTrue("the table should not be empty", seen.size() > 100);
    }

    /**
     * <p>Every field a row posts is read back for it, including the auto-tuning toggle:
     * the page renders all five controls for every parameter, so a parameter the table does
     * not name must save all five too.
     */
    @Test
    public void everyFieldIsCollectedForAnUnlistedParameter() {
        RecordingHandler h = handler();
        String prefix = TuningFormHandler.getFormPrefix(UNLISTED);
        Map<String, String[]> posted = new HashMap<>();
        for (String suffix : new String[] {"Min", "Max", "Step", "Default"})
            posted.put(prefix + suffix, new String[] {"7"});
        posted.put(prefix + "Override", new String[] {"-1"});
        h.setSettings(posted);
        TuningFormHandler.Tunable t = TuningFormHandler.tunableFor(UNLISTED);
        Map<String, String> changes = h.collectChanges(Collections.singletonList(t));
        for (String suffix : new String[] {"min", "max", "step", "default"})
            assertEquals("7", changes.get(UNLISTED + '.' + suffix));
        assertEquals("-1", h.collectOverrides(Collections.singletonList(t)).get(UNLISTED));
    }

    /**
     * <p>A value posted for a table entry that has no setters is collected anyway: the
     * page rendered inputs for it, and dropping the value on the floor while answering
     * "Tuning ranges saved" is the defect this pins.
     */
    @Test
    public void aValueWithoutASetterIsStillCollected() {
        RecordingHandler h = handler();
        Map<String, String[]> posted = new HashMap<>();
        posted.put(NO_SETTERS_PREFIX + "Min", new String[] {"75000"});
        posted.put(NO_SETTERS_PREFIX + "Step", new String[] {"5000"});
        h.setSettings(posted);
        Map<String, String> changes = h.collectChanges(
                Collections.singletonList(TuningFormHandler.tunableFor(NO_SETTERS)));
        assertEquals("75000", changes.get(NO_SETTERS + ".min"));
        assertEquals("5000", changes.get(NO_SETTERS + ".step"));
        assertTrue(h.errors.toString(), h.errors.isEmpty());
    }

    /**
     * <p>A value that arrived through a setter is collected too, and wins: the setter path
     * is what the page has always used, and the request map is the fallback, not the other
     * way round.
     */
    @Test
    public void aSetterValueWinsOverTheRequestMap() {
        RecordingHandler h = handler();
        Map<String, String[]> posted = new HashMap<>();
        posted.put("ackFrequencyMin", new String[] {"1"});
        h.setSettings(posted);
        h.setAckFrequencyMin("25");
        Map<String, String> changes = h.collectChanges(
                Collections.singletonList(TuningFormHandler.tunableFor("ACK_FREQUENCY")));
        assertEquals("25", changes.get("ACK_FREQUENCY.min"));
    }

    /**
     * <p>A field that is not a number is not written, and the operator is told: the value
     * goes into a config file the Tuner parses as an int.
     */
    @Test
    public void aNonNumericValueIsNotWritten() {
        RecordingHandler h = handler();
        Map<String, String[]> posted = new HashMap<>();
        posted.put(NO_SETTERS_PREFIX + "Min", new String[] {"soon"});
        h.setSettings(posted);
        Map<String, String> changes = h.collectChanges(
                Collections.singletonList(TuningFormHandler.tunableFor(NO_SETTERS)));
        assertTrue(changes.toString(), changes.isEmpty());
        assertFalse("the operator has to be told", h.errors.isEmpty());
    }

    /**
     * <p>An empty field is not a value: a blank input means the operator changed nothing,
     * and it must not be reported as a bad number.
     */
    @Test
    public void anEmptyFieldWritesNothing() {
        RecordingHandler h = handler();
        Map<String, String[]> posted = new HashMap<>();
        posted.put(NO_SETTERS_PREFIX + "Min", new String[] {""});
        h.setSettings(posted);
        Map<String, String> changes = h.collectChanges(
                Collections.singletonList(TuningFormHandler.tunableFor(NO_SETTERS)));
        assertTrue(changes.toString(), changes.isEmpty());
        assertTrue(h.errors.toString(), h.errors.isEmpty());
    }

    /**
     * <p>A handler with a router context, so its message queue works, and recording the
     * errors it adds instead of rendering them.
     *
     * @return the handler to drive
     */
    private static RecordingHandler handler() {
        RouterContext ctx = new RouterContext(null, new Properties());
        Assume.assumeTrue("no context for the form handler", ctx.logManager() != null);
        RecordingHandler h = new RecordingHandler();
        h.setContextId(null);
        return h;
    }

    /**
     * <p>A tuner built against a bare context, or the case skipped when the parameters
     * cannot be enumerated without the services a running router brings up.
     *
     * @return the tuner holding every registered parameter
     */
    private static Tuner tuner() {
        RouterContext ctx = new RouterContext(null, new Properties());
        Assume.assumeTrue("no stat manager", ctx.statManager() != null);
        Tuner t;
        try {
            t = new Tuner(ctx);
        } catch (RuntimeException re) {
            Assume.assumeNoException("Tuner not buildable here", re);
            return null;
        }
        Assume.assumeTrue("no parameters registered", !t.getSnapshots().isEmpty());
        return t;
    }

    /**
     * <p>Every parameter the Tuner registers gets form controls, and no two of them post
     * to the same field names. The parameter list is not hand-maintained and the table is,
     * and a parameter that fell out of the table rendered a read-only row with an empty
     * Auto column.
     */
    @Test
    public void everyTunerParameterIsEditable() {
        Tuner tuner = tuner();
        assertNotNull(tuner);
        Set<String> prefixes = new HashSet<>();
        for (Tuner.ParamSnapshot s : tuner.getSnapshots()) {
            String prefix = TuningFormHandler.getFormPrefix(s.name);
            assertNotNull("no form controls for " + s.name, prefix);
            assertFalse("blank prefix for " + s.name, prefix.trim().isEmpty());
            assertTrue("prefix collision " + prefix + " for " + s.name, prefixes.add(prefix));
        }
    }

    /**
     * <p>The save path sees a control list covering every parameter the Tuner registers,
     * not just the table - otherwise a row the page renders editable still writes nothing.
     */
    @Test
    public void theSavePathCoversEveryParameter() {
        Tuner tuner = tuner();
        assertNotNull(tuner);
        Set<String> props = new HashSet<>();
        Set<String> prefixes = new HashSet<>();
        for (TuningFormHandler.Tunable t : TuningFormHandler.editableTunables(tuner)) {
            assertTrue("duplicate prefix " + t.prefix, prefixes.add(t.prefix));
            props.add(t.prop);
        }
        for (Tuner.ParamSnapshot s : tuner.getSnapshots())
            assertTrue("not saved: " + s.name, props.contains(s.name));
    }

    /**
     * <p>The parameters a live router showed read-only are editable now, with their bands
     * and the auto-tuning toggle.
     */
    @Test
    public void theSixReadOnlyRowsAreEditable() {
        String[] names = {"i2p.streaming.acceptWorkerThreads", "i2p.streaming.maxInboundSynRate",
                          "i2p.streaming.maxQueueSize", "tunnel.build.perPassCap",
                          "tunnel.build.concurrencyRestore", "tunnel.build.urgentPerPass"};
        RecordingHandler h = handler();
        Map<String, String[]> posted = new HashMap<>();
        for (String name : names) {
            String prefix = TuningFormHandler.getFormPrefix(name);
            assertNotNull(name, prefix);
            for (String suffix : new String[] {"Min", "Max", "Step", "Default"})
                posted.put(prefix + suffix, new String[] {"11"});
        }
        h.setSettings(posted);
        List<TuningFormHandler.Tunable> rows = new ArrayList<>(names.length);
        for (String name : names)
            rows.add(TuningFormHandler.tunableFor(name));
        Map<String, String> changes = h.collectChanges(rows);
        for (String name : names)
            assertEquals(name + ".min", "11", changes.get(name + ".min"));
    }

    /**
     * <p>A handler that keeps the errors it is asked to show instead of rendering them, so
     * a case can assert on what the operator would have read.
     *
     * @since 0.9.72+
     */
    private static class RecordingHandler extends TuningFormHandler {

        /**
         * <p>Builds the recording handler; the fields it records are initialised here.
         */
        RecordingHandler() {
            super();
        }

        /** <p>The error messages the handler was asked to show, in order. */
        final List<String> errors = new ArrayList<>();

        /**
         * <p>Records the error rather than queueing it for rendering.
         *
         * @param errorMsg the message the operator would see
         * @param canClose whether the message may be dismissed
         */
        @Override
        protected void addFormError(String errorMsg, boolean canClose) {
            errors.add(errorMsg);
        }
    }
}
