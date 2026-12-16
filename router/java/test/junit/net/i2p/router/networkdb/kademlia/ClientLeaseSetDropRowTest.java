package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

/**
 * <p>What the client LeaseSet refresh pass says about the destinations it stopped
 * tracking.
 * <p>The pass runs every 12 seconds and used to write one DEBUG row per destination it
 * dropped - 3,185 rows in 64 minutes, on top of the one row per minute that already
 * counts them. The names now ride on that row, capped, with the count of the ones left
 * out, so a reader still learns which destination fell out of tracking without paying a
 * row each.
 *
 * @since 0.9.72+
 */
public class ClientLeaseSetDropRowTest {

    /** <p>Runs the static row builder; it holds no state. */
    public ClientLeaseSetDropRowTest() {}

    /**
     * <p>A pass that dropped nothing adds no continuation line - the row stays one line
     * with its three counts.
     */
    @Test
    public void aPassThatDroppedNothingNamesNobody() {
        assertEquals("", KademliaNetworkDatabaseFacade.droppedNames(Collections.<String>emptyList(), 0));
    }

    /**
     * <p>Every dropped destination is named when there are few enough of them, on one
     * continuation line, and nothing is reported as left out.
     */
    @Test
    public void everyDropIsNamedWhenTheyAllFit() {
        List<String> names = Arrays.asList("[ynog4msy]", "[27w7unnj]");
        assertEquals("\n* Dropped [ynog4msy] [27w7unnj]",
                     KademliaNetworkDatabaseFacade.droppedNames(names, names.size()));
    }

    /**
     * <p>Past the cap the row counts what it left out instead of naming it, so the
     * number of names on the row never grows with the NetDb.
     */
    @Test
    public void aLongerDropListCountsWhatItLeftOut() {
        List<String> names = Arrays.asList("[a1111111]", "[b2222222]", "[c3333333]", "[d4444444]",
                                           "[e5555555]", "[f6666666]");
        assertEquals("\n* Dropped [a1111111] [b2222222] [c3333333] [d4444444] [e5555555] [f6666666]" +
                     " + 4 more",
                     KademliaNetworkDatabaseFacade.droppedNames(names, names.size() + 4));
    }

    /**
     * <p>A single drop still reads as a drop, not as a list - the label is the same
     * whatever the count, so the row is greppable for one term.
     */
    @Test
    public void aSingleDropUsesTheSameLabel() {
        List<String> names = Collections.singletonList("[647u2tkd]");
        assertEquals("\n* Dropped [647u2tkd]", KademliaNetworkDatabaseFacade.droppedNames(names, 1));
    }
}
