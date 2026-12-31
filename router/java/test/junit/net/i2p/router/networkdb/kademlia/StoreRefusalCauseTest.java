package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Locale;

import org.junit.Test;

/**
 * <p>What a refused LeaseSet store is counted as.
 *
 * <p>Only one refusal cause was ever counted - the key mismatch - and every other one was
 * visible only as a log row that is throttled per key: an expired LeaseSet, a bad
 * signature, an expiry too far in the future, a clock-skewed publish. The mix of refusals
 * could not be added up, graphed, or compared between routers. The cause becomes part of
 * the stat name, which means the reason sentence has to be reduced to a stable label:
 * several reasons carry a duration or a hash in the middle, and those parts change every
 * time the same refusal happens.
 *
 * <p>The mapping is a static taking the reason as an argument, so no NetDb, clock or
 * network is needed to run these cases.
 *
 * @since 0.9.72+
 */
public class StoreRefusalCauseTest {

    /** <p>Runs the cases; each one supplies its own reason string. */
    public StoreRefusalCauseTest() {
        super();
    }

    /**
     * <p>A reason that carries a duration in the middle has to map to the same label every
     * time. "LeaseSet expired 4m ago" and "LeaseSet expired 2h ago" are one cause, and a
     * label that kept the duration would split them into two counters and report a mix that
     * does not exist.
     */
    @Test
    public void aDurationInTheReasonDoesNotSplitTheCause() {
        String a = KademliaNetworkDatabaseFacade.refusalCause("LeaseSet expired 4m ago");
        String b = KademliaNetworkDatabaseFacade.refusalCause("LeaseSet expired 2h ago");
        assertEquals(a, b);
        assertEquals("leaseset_expired", a);
    }

    /**
     * <p>The key-mismatch reason ends in a hash. It already has its own counter and its own
     * handling path - it does not implicate the key - so it keeps its own label rather than
     * collapsing into a generic one.
     */
    @Test
    public void theKeyMismatchKeepsItsOwnCause() {
        assertEquals("key_mismatch",
                     KademliaNetworkDatabaseFacade.refusalCause(
                             "Key does not match the LeaseSet destination [gl6ngqgm]"));
    }

    /**
     * <p>A hash anywhere in the reason is a variable part, not part of the cause. Two
     * different destinations refused for the same reason must land in one counter.
     */
    @Test
    public void aHashInTheReasonDoesNotSplitTheCause() {
        assertEquals(KademliaNetworkDatabaseFacade.refusalCause("BAD Family r1 abcdef"),
                     KademliaNetworkDatabaseFacade.refusalCause("BAD Family r9 zzzzzz"));
    }

    /**
     * <p>The cause is a stat name, and a stat name has to be one string on every router.
     * Turkish folds a dotted capital I to a dotless ı, so an unqualified toLowerCase()
     * writes "ınvalid_leaseset_signature" on a tr_TR router and
     * "invalid_leaseset_signature" everywhere else - two counters for one refusal.
     */
    @Test
    public void theCauseDoesNotDependOnTheDefaultLocale() {
        Locale saved = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            assertEquals("invalid_leaseset_signature",
                         KademliaNetworkDatabaseFacade.refusalCause(
                                 "Invalid LeaseSet signature"));
        } finally {
            Locale.setDefault(saved);
        }
    }

    /**
     * <p>A plain reason with no variable part maps to its own words, lower-cased so the
     * stat name is stable, and stays readable enough to grep the log for.
     */
    @Test
    public void aPlainReasonMapsToItsOwnWords() {
        assertEquals("invalid_leaseset_signature",
                     KademliaNetworkDatabaseFacade.refusalCause("Invalid LeaseSet signature"));
        assertEquals("the_leaseset_publishes_no_destination_to_compare_the_key_against",
                     KademliaNetworkDatabaseFacade.refusalCause(
                             "The LeaseSet publishes no destination to compare the key against"));
    }

    /**
     * <p>The stat name is the prefix plus the cause, so the counters of one router read as
     * a list of causes and each name is something a log grep can be checked against.
     */
    @Test
    public void theStatNameCarriesTheCause() {
        String name = KademliaNetworkDatabaseFacade.STAT_STORE_REFUSED_PREFIX +
                      KademliaNetworkDatabaseFacade.refusalCause("LeaseSet expired 4m ago");
        assertEquals("netDb.storeRefused.leaseset_expired", name);
    }

    /**
     * <p>A stat name is a single token in every tool that reads the stat dump, so a cause
     * with a space in it has to be flattened rather than written into the name as-is.
     */
    @Test
    public void theCauseIsASingleToken() {
        for (String reason : new String[] {
                "LeaseSet expired 4m ago",
                "Invalid LeaseSet signature",
                "Key does not match the LeaseSet destination [gl6ngqgm]",
                "LeaseSet expires 3d in the future, beyond the 1h limit"}) {
            String cause = KademliaNetworkDatabaseFacade.refusalCause(reason);
            assertFalse("no spaces in a stat name: " + cause, cause.contains(" "));
            assertFalse("no empty segment: " + cause, cause.isEmpty());
            assertFalse("no trailing punctuation: " + cause,
                        cause.endsWith(",") || cause.endsWith("."));
        }
    }

    /**
     * <p>An empty or blank reason is not a cause, and a label of "unknown" says the
     * mapping needs attention instead of producing an empty stat name that reads as a
     * bucket of nothing.
     */
    @Test
    public void anEmptyReasonFallsBackToAWord() {
        assertEquals("unknown", KademliaNetworkDatabaseFacade.refusalCause(" 42"));
        assertEquals("unknown", KademliaNetworkDatabaseFacade.refusalCause(""));
    }

    /**
     * <p>A cause that the console can read but a dashboard cannot is only half a counter.
     * A Prometheus metric name is {@code [a-zA-Z0-9_:]} and nothing else, and the exporter on
     * a live router dropped both store-refusal counters outright: they were on the stats page
     * with data behind them and absent from the metrics dump, because the cause labels were
     * joined with a hyphen. The underscore is the one separator both readers accept, and no
     * other stat name in this tree carries a hyphen.
     */
    @Test
    public void everyCauseSurvivesAPrometheusMetricName() {
        for (String reason : new String[] {
                "LeaseSet expired 4m ago",
                "Invalid LeaseSet signature",
                "Key does not match the LeaseSet destination [gl6ngqgm]",
                "LeaseSet form is stale (its bytes changed after rendering)",
                "The LeaseSet publishes no destination to compare the key against"}) {
            String cause = KademliaNetworkDatabaseFacade.refusalCause(reason);
            assertTrue("a cause label of [a-z0-9_]+ only: " + cause,
                       cause.matches("[a-z0-9_]+"));
            // What the exporter emits is the stat name with its dots turned to
            // underscores, so that form is what has to be a legal metric name.
            String metric = (KademliaNetworkDatabaseFacade.STAT_STORE_REFUSED_PREFIX + cause)
                            .replace('.', '_');
            assertTrue("not a Prometheus metric name: " + metric,
                       metric.matches("[a-zA-Z0-9_:]+"));
        }
    }

    /**
     * <p>A cause a future release introduces still gets its own counter: the mapping must
     * not collapse unrecognised reasons into a known one, or a new refusal hides inside an
     * old graph.
     */
    @Test
    public void anUnrecognisedReasonGetsItsOwnCause() {
        String cause = KademliaNetworkDatabaseFacade.refusalCause(
                "LeaseSet form is stale (its bytes changed after rendering)");
        assertEquals("leaseset_form_is_stale", cause);
        assertFalse(cause.equals(KademliaNetworkDatabaseFacade.refusalCause(
                                 "LeaseSet expired 4m ago")));
    }
}
