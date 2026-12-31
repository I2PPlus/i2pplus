package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import net.i2p.util.Log;

import org.junit.Test;

/**
 * <p>How the pinned-parameter rows are written, as opposed to what makes a parameter
 * count as pinned.
 * <p>The DEBUG row names up to a screenful of parameters, and a row that puts them all
 * on one rendered line is unreadable: measured on a live router, twelve names with
 * their reasons ran to 470 characters on a single line, past the point where the
 * log page wraps a value out of sight. One parameter per continuation line keeps
 * every rendered line inside the house limit, and the header has to say how many
 * of the pinned set the row names, or a capped list reads as the whole set.
 * <p>The WARN row is a head and a list of segments handed to {@link Log#packRow}, which
 * fills each line to the column and breaks only between segments. Its rendered line count
 * is pinned here because the row fires every five minutes and the viewport pays for every
 * line: the live worst case measured 21 rendered lines, 589 lines in the three log files
 * then on disk, about a pinned set that had not changed between rows. Each actionable
 * category names one parameter, and a capped list that runs past its cap must not leave a
 * separator behind with nothing after it.
 *
 * @since 0.9.72+
 */
public class TunerPinnedParamRowTest {

    /**
     * <p>Runs the presentation cases; every value under test is passed in, so the
     * instance holds no state.
     */
    public TunerPinnedParamRowTest() {
    }

    /** <p>The absolute ceiling on one emitted log line, as the house rules set it. */
    private static final int MAX_LINE = 100;

    /** <p>The continuation prefix each entry is written behind. */
    private static final String CONTINUATION = "\n* ";

    /**
     * <p>The header names the row and how much of the pinned set it goes on to
     * name. A capped list that does not say it is capped is a tally of twelve, not
     * a tally of fifty-two.
     */
    @Test
    public void headerSaysHowMuchItNames() {
        assertTrue(Tuner.pinnedParamsHeader(12, 52).startsWith("Pinned parameters by name -> 12 of 52"));
        assertTrue(Tuner.pinnedParamsHeader(7, 7).startsWith("Pinned parameters by name -> 7"));
    }

    /**
     * <p>The list mixes parameters judged over the slow cycle with parameters judged
     * over the fast one, so "pushed 13 cycles" on one line is a hold four times as
     * long as the same words on the next. The header says what a cycle is for each.
     */
    @Test
    public void headerNamesBothCyclePeriods() {
        String header = Tuner.pinnedParamsHeader(12, 52);
        assertTrue(header, header.contains("slow cycle 15s"));
        assertTrue(header, header.contains("fast cycle 5s"));
        assertTrue("the header stays inside the line limit", header.length() <= MAX_LINE);
    }

    /**
     * <p>A cleared set still gets a row, and says it cleared: the row is due when
     * the previous one counted something and this one counts nothing, and a row
     * that named nothing would read as a line that failed to print.
     */
    @Test
    public void clearedSetSaysNone() {
        assertEquals("Pinned parameters by name -> none", Tuner.pinnedParamsHeader(0, 0));
    }

    /**
     * <p>Every reason the Tuner has for a pin is carried on the parameter's own
     * line, after the bound it sits on, joined with commas.
     */
    @Test
    public void entryCarriesTheBoundAndEveryReason() {
        assertEquals("udp.peer.maxSendWindow at minimum, fast cycle, signal unmoved",
                     Tuner.pinnedParamEntry("udp.peer.maxSendWindow", true, true, false, false, false, true, 0));
        assertEquals("i2p.router.maxDispatchAge at maximum",
                     Tuner.pinnedParamEntry("i2p.router.maxDispatchAge", false, false,
                                            false, false, false, false, 0));
    }

    /**
     * <p>A parameter sitting on a band that genuinely binds and a parameter a branch is
     * driving past its bound every cycle look the same in every other segment of the
     * row, and they need different fixes - widen the band, or correct the condition.
     * The count is what tells them apart: measured live, four parameters reported
     * {@code signal unmoved} at a bound while a congestion predicate that was true on
     * every pass asked past their band 64 times an hour.
     */
    @Test
    public void entrySaysWhetherABranchIsDrivingItPastTheBound() {
        assertEquals("tunnel.build.maxConcurrent at minimum",
                     Tuner.pinnedParamEntry("tunnel.build.maxConcurrent", true, false, false, false, false, false, 0));
        assertEquals("udp.peer.minRTO at minimum, pushed 64 cycles",
                     Tuner.pinnedParamEntry("udp.peer.minRTO", true, false, false, false, false, false, 64));
    }

    /**
     * <p>A band that runs from the shipped default to the bound the value is stuck at
     * needs a different fix from a band with room the ladder has not used: the first is
     * widened, the second is a rule to correct. Measured on a live router eight
     * parameters sat at the end of such a band - {@code MAX_RI_LOOKUP_TIME} ships
     * 5,000ms with a band of 5,000-12,000 and was pinned at 12,000, {@code
     * netdb.resendTimeout} ships 30,000ms with a band of 15,000-30,000 and was pinned at
     * 15,000 - and the row said only "at maximum" or "at minimum", which is equally true
     * of a pin in a band that has room left.
     */
    @Test
    public void entrySaysWhenTheBandEndsAtTheDefault() {
        assertEquals("MAX_RI_LOOKUP_TIME at maximum, default at the other bound",
                     Tuner.pinnedParamEntry("MAX_RI_LOOKUP_TIME", false, false, false,
                                            false, true, false, 0));
        assertEquals("netdb.resendTimeout at minimum, default at the other bound",
                     Tuner.pinnedParamEntry("netdb.resendTimeout", true, false, false, false,
                                            true, false, 0));
    }

    /**
     * <p>A parameter whose stat has never produced a number is explained by that
     * alone. Its default being outside the band is a second route to the same fix,
     * and printing both would spend the line on a reason the reader cannot act on
     * twice.
     */
    @Test
    public void noSignalOutranksTheDefault() {
        assertEquals("udp.peer.initRTO at minimum, no signal",
                     Tuner.pinnedParamEntry("udp.peer.initRTO", true, false, true, true, false, false, 0));
    }

    /**
     * <p>The count is carried when the entry still fits one log line, and dropped when
     * a long name carrying every other reason at once would push it past the house
     * limit - a wrapped entry hides the bound the entry exists to name, and the count
     * is the least of the reasons on it.
     */
    @Test
    public void thePushedCountIsDroppedRatherThanBreakTheLine() {
        assertEquals("udp.peer.minRTO at minimum, pushed 64 cycles",
                     Tuner.pinnedParamEntry("udp.peer.minRTO", true, false, false, false, false, false, 64));
        String longest = "ntcp.sendFinisher.queueCapacity";
        String entry = Tuner.pinnedParamEntry(longest, true, true, false, true, false, true, 123456);
        assertEquals(longest + " at minimum, fast cycle, default out of range, signal unmoved", entry);
        assertTrue(entry, entry.length() <= Tuner.PINNED_ENTRY_MAX_CHARS);
    }

    /**
     * <p>Every reason is written most to least actionable and carried only while the
     * entry fits one line: on the longest name in the tree with every reason at once, the
     * cycle count goes first and then the shortest of the rest, rather than the entry
     * wrapping and hiding the bound it exists to name.
     */
    @Test
    public void reasonsAreCarriedOnlyWhileTheEntryFits() {
        String longest = "ntcp.sendFinisher.queueCapacity";
        String entry = Tuner.pinnedParamEntry(longest, true, true, false, true, true, true, 123456);
        assertEquals(longest + " at minimum, fast cycle, default out of range, signal unmoved",
                     entry);
        assertTrue(entry, entry.length() <= Tuner.PINNED_ENTRY_MAX_CHARS);
        // the same name with room left does carry the band reason
        String shorter = Tuner.pinnedParamEntry("netdb.resendTimeout", true, false, false,
                                                false, true, false, 0);
        assertTrue(shorter, shorter.endsWith(", default at the other bound"));
    }

    /**
     * <p>No entry may contain a line break, and the longest entry the row can
     * produce - a long name at a bound with every reason at once - still fits one
     * log line behind the continuation prefix.
     */
    @Test
    public void everyEntryFitsOneLogLine() {
        String longest = "ntcp.sendFinisher.queueCapacity";
        String entry = Tuner.pinnedParamEntry(longest, true, true, false, true, true, true, 123456);
        assertFalse(entry, entry.contains("\n"));
        assertTrue(entry, (CONTINUATION + entry).length() <= MAX_LINE);
        for (String name : new String[] {"i2p.router.maxDispatchAge", "udp.peer.concurrentMaxMessages",
                                         "ntcp.sendFinisher.queueCapacity", "udp.peer.initConcurrentMsgs"}) {
            String line = CONTINUATION + Tuner.pinnedParamEntry(name, true, true, false, true, true, true, 123456);
            assertTrue(line, line.length() <= MAX_LINE);
        }
    }

    /** <p>How many entries a capped category list names before it says so. */
    private static final int LIST_LIMIT = 8;

    /**
     * <p>A category the row can act on names its parameters, up to the cap. The count
     * above the list says how many there are; the names are what the reader edits.
     */
    @Test
    public void namesUpToTheCapAreCollected() {
        List<String> names = new ArrayList<>(LIST_LIMIT + 1);
        for (int i = 1; i <= LIST_LIMIT; i++)
            Tuner.addPinnedName(names, i, LIST_LIMIT, "param" + i);
        assertEquals("param1 * param2 * param3 * param4 * param5 * param6 * param7 * param8",
                     String.join(" * ", names));
    }

    /**
     * <p>The entry past the cap says the list is capped - once. Every entry after that adds
     * nothing: a second cap notice is clutter on the rendered line, and the count above the
     * list already says how many there are.
     */
    @Test
    public void theCapSaysItIsACapOnce() {
        List<String> names = new ArrayList<>(LIST_LIMIT + 1);
        Tuner.addPinnedName(names, 1, LIST_LIMIT, "only");
        assertEquals(Arrays.asList("only"), names);
        for (int i = 2; i <= LIST_LIMIT + 3; i++)
            Tuner.addPinnedName(names, i, LIST_LIMIT, "param" + i);
        assertEquals("only * param2 * param3 * param4 * param5 * param6 * param7 * param8 * and more",
                     String.join(" * ", names));
        assertEquals("one entry per named parameter plus one cap notice", LIST_LIMIT + 1,
                     names.size());
    }

    /**
     * <p>The names are laid out by the packer rather than joined onto one line. The measured
     * row put a whole capped list on a single continuation line: "udp.peer.concurrentMaxMessages
     * ships 256 range 256-1024" and seven more of the same shape ran 454 columns, four times
     * the page, and 12 such lines came out of one 78-minute window. The packer moves an entry
     * whole onto the next line, so a long parameter name costs a line and never a split value.
     */
    @Test
    public void aFullListStaysInsideThePage() {
        List<String> names = new ArrayList<>(LIST_LIMIT + 1);
        for (int i = 1; i <= LIST_LIMIT; i++)
            Tuner.addPinnedName(names, i, LIST_LIMIT,
                                "udp.peer.concurrentMaxMessages ships 256 range 256-1024");
        String packed = Log.packList(names);
        for (String line : packed.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
            assertTrue("a continuation line is missing its prefix: " + line,
                       line.isEmpty() || line.startsWith(CONTINUATION.substring(1)));
        }
        StringBuilder joined = new StringBuilder();
        for (String line : packed.split("\n")) {
            if (line.isEmpty()) {continue;}
            if (joined.length() > 0) {joined.append(" * ");}
            joined.append(line.substring(2));
        }
        assertEquals("every entry intact, none split", LIST_LIMIT,
                     joined.toString().split(" \\* ").length);
    }

    /**
     * <p>An empty category names nothing, and names nothing without spending a line: a
     * dangling continuation prefix with no value behind it is the clutter this row already
     * had once, when a capped list left its separator on the page.
     */
    @Test
    public void anEmptyListSpendsNoLine() {
        assertEquals("", Log.packList(new ArrayList<String>()));
        assertEquals("", Log.packList(null));
    }

    /**
     * <p>A band built to exclude its shipped default holds the value at the bound nearest
     * that default on purpose: {@code RED_MIN_THRESHOLD} ships 65,536B with a band starting
     * at 583,437B, because the band is derived from the queue this router set. A value
     * parked there is stopped by a bound that is correct by construction, not by a band that
     * should have been wider.
     */
    @Test
    public void aDeliberateFloorIsNotAStuckLever() {
        assertTrue(Tuner.pinnedAtDeliberateBound(-1, 65_536, 583_437, 9_335_000, true));
        // the far end of the same band is still the band-end finding
        assertFalse(Tuner.pinnedAtDeliberateBound(1, 65_536, 583_437, 9_335_000, true));
        // a default sitting exactly on the bound is the untuned state, which
        // pinnedAtDefault() already reports as held at the default
        assertFalse(Tuner.pinnedAtDeliberateBound(-1, 2, 2, 8, true));
        // and a band that contains its default says nothing of the kind
        assertFalse(Tuner.pinnedAtDeliberateBound(-1, 4, 2, 8, false));
    }

    /**
     * <p>A tally of one is one parameter. The measured row wrote "At maximum: 1 params"
     * and "Band ends where the tuner wants to go: 1 params" in the same entry.
     */
    @Test
    public void aTallyOfOneIsSingular() {
        assertEquals(" param", Tuner.paramNoun(1));
        assertEquals(" params", Tuner.paramNoun(0));
        assertEquals(" params", Tuner.paramNoun(2));
        assertEquals(" params", Tuner.paramNoun(91));
    }

    /**
     * <p>The criterion for a pin rides the head rather than opening a line of its own.
     * Both of its numbers are constants, so every row spent a rendered line restating the
     * same definition - and a reader who does not know what counts as pinned still has to
     * be able to read the count, so the words stay, beside the number they explain.
     */
    @Test
    public void theCriterionRidesTheHead() {
        String head = Tuner.pinnedHead(46, 137);
        assertTrue(head, head.startsWith("Parameters pinned at a range bound -> 46 of 137"));
        assertTrue(head, head.contains("(held 5m of the last 16 min)"));
        assertFalse("the head is one line: " + head, head.contains("\n"));
        assertTrue("the head leaves the line room for a segment: " + head.length(),
                   head.length() <= MAX_LINE - 20);
    }

    /**
     * <p>The fast-cycle segment names the window a fast pin is measured over, which is
     * what tells it apart from a pin in the headline count. The cycle period and the
     * settle time the window is made of are constants the window already accounts for -
     * the row used to print all three and spend 31 columns on them.
     */
    @Test
    public void theFastSegmentNamesItsWindow() {
        assertEquals("Fast-cycle params at a bound: 6 of 12 (5 min window)",
                     Tuner.fastCycleSegment(6, 12));
    }

    /**
     * <p>The longest hold is a count of cycles, not a second copy of the window the head
     * has just printed.
     */
    @Test
    public void theMostPinnedSegmentDoesNotRepeatTheWindow() {
        String seg = Tuner.mostPinnedSegment("ntcp.maxWriteBufs", 64);
        assertEquals("Most pinned: ntcp.maxWriteBufs (64 of 64 cycles)", seg);
        assertFalse(seg, seg.contains("min"));
    }

    /**
     * <p>The live worst case - 46 of 137 pinned, every category populated, each of the
     * three actionable ones named - renders in nine lines, every one inside the page. It
     * used to render 21, and the row fires every five minutes: 589 lines in the three log
     * files then on disk, about a pinned set that had not changed between rows. The
     * rendered line count is what the viewport pays for, so it is pinned here rather than
     * left to the packer.
     */
    @Test
    public void theLiveWorstCaseRendersNineLines() {
        String row = Tuner.pinnedRow(46, 137, 21, 25, 19, 17, 9, 9,
                                     names(9, "udp.peer.concurrentMaxMessages " +
                                              "ships 256 range 256-1024"),
                                     17, names(17, "MAX_RI_LOOKUP_TIME " +
                                                   "default 5000 outside 5000-12000"),
                                     19, names(19, "udp.peer.initConcurrentMsgs " +
                                                   "moved 23 times"),
                                     6, 12, 2, "ntcp.maxWriteBufs", 64);
        String[] lines = row.split("\n");
        assertTrue("the row renders " + lines.length + " lines:\n" + row, lines.length <= 9);
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>The row names one parameter per actionable category and does not carry the
     * collector's cap notice: the label beside the name already counts the category, and a
     * notice landing directly before the next label reads as though it belonged to that
     * one.
     */
    @Test
    public void theRowNamesOneParameterPerCategoryAndSaysNoMore() {
        String row = Tuner.pinnedRow(46, 137, 21, 25, 0, 0, 0, 9,
                                     names(9, "MAX_RI_LOOKUP_TIME ships 5000 range 5000-12000"),
                                     0, new ArrayList<String>(), 0, new ArrayList<String>(),
                                     0, 0, 0, "ntcp.maxWriteBufs", 64);
        assertTrue(row, row.contains("Band ends where the tuner wants to go: 9 params"));
        assertTrue(row, row.contains("MAX_RI_LOOKUP_TIME ships 5000 range 5000-12000"));
        assertFalse("the label's count is the cap notice: " + row, row.contains("and more"));
    }

    /**
     * <p>A category with nothing in it spends no segment and no line: the empty lists the
     * cycle hands over must not leave a label, a separator or a blank continuation
     * behind.
     */
    @Test
    public void anEmptyCategorySpendsNoSegment() {
        String row = Tuner.pinnedRow(1, 137, 1, 0, 0, 13, 4, 0, new ArrayList<String>(), 0,
                                     new ArrayList<String>(), 0, new ArrayList<String>(),
                                     0, 0, 0, "router.throttleRejectExponent", 20);
        for (String absent : new String[] {"Band ends", "Factory default", "Signal unmoved",
                                           "No signal read", "Fast-cycle", "already-read"}) {
            assertFalse(absent + " reported from an empty category: " + row,
                        row.contains(absent));
        }
        assertEquals(row, 4, row.split("\n").length);
    }

    /**
     * <p>Collects a category's names the way the tuning cycle does, through the same cap
     * the row uses.
     *
     * @param count how many parameters the category holds
     * @param entry the entry form the cycle writes for each of them
     * @return the collected list, capped as the row caps it
     */
    private static List<String> names(int count, String entry) {
        List<String> names = new ArrayList<>(2);
        for (int i = 1; i <= count; i++)
            Tuner.addPinnedName(names, i, Tuner.PINNED_NAME_LIMIT, entry);
        return names;
    }
}
