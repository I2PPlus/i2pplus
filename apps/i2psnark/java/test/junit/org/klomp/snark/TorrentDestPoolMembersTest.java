package org.klomp.snark;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/**
 * <p>The value of the poolMembers session property snark pushes for the console's pool
 * tooltip.
 *
 * <p>The router drops any session config property longer than 255 characters - the session
 * config is serialized before it is signed, and a longer value cannot be carried - and snark
 * pushed longer values than that. Measured on a live router, one pool pushed 263, 287 and 304
 * characters as torrents joined, six rows across the inbound and outbound copies, every one
 * of them dropped: the tooltip the property exists for never appeared, and the router warned
 * about it each time.
 *
 * <p>Truncating at the limit keeps the tooltip - the torrents that fit are named, and the
 * count of those that do not says the list is short rather than complete.
 *
 * @since 0.9.72+
 */
public class TorrentDestPoolMembersTest {

    /** <p>The limit the router enforces, in characters. */
    private static final int LIMIT = TorrentDest.MAX_MEMBERS_CHARS;

    /**
     * <p>Runs the join; it is static and pure, so the instance holds no state.
     */
    public TorrentDestPoolMembersTest() {
    }

    /**
     * <p>A pool whose names fit is joined in assignment order, unchanged.
     */
    @Test
    public void aPoolThatFitsIsJoinedInOrder() {
        assertEquals("I2P Propaganda|Banksy",
                     TorrentDest.poolMembers(Arrays.asList("I2P Propaganda", "Banksy"), LIMIT));
    }

    /**
     * <p>An empty pool has no value, and a single name that fits is that name.
     */
    @Test
    public void anEmptyPoolHasNoValue() {
        assertEquals("", TorrentDest.poolMembers(Collections.<String>emptyList(), LIMIT));
        assertEquals("Banksy", TorrentDest.poolMembers(Arrays.asList("Banksy"), LIMIT));
    }

    /**
     * <p>A name carrying the separator would otherwise read as an extra torrent, so it is
     * rewritten with a space - the behaviour the property has always had.
     */
    @Test
    public void aSeparatorInANameBecomesASpace() {
        assertEquals("Foo Bar|Baz",
                     TorrentDest.poolMembers(Arrays.asList("Foo|Bar", "Baz"), LIMIT));
    }

    /**
     * <p>The live shape: the joined names run past the limit, so the value is cut at the
     * last whole name that fits with room for the marker, and the marker says how many
     * torrents are missing. The names that survive are the first assigned, not an arbitrary
     * subset.
     */
    @Test
    public void aPoolPastTheLimitKeepsTheFirstNamesAndCountsTheRest() {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            names.add("Torrent number " + i + " with a moderately long display name");
        }
        String joined = TorrentDest.poolMembers(names, LIMIT);
        assertTrue("over the limit (" + joined.length() + "): " + joined, joined.length() <= LIMIT);
        assertTrue("names the missing torrents: " + joined, joined.endsWith(" (+8)"));
        assertTrue("keeps the first assigned: " + joined,
                   joined.startsWith("Torrent number 0 with a moderately long display name|"));
        assertEquals("one name per segment", 4, joined.split("\\|").length);
    }

    /**
     * <p>A name that fits exactly at the limit is kept - the boundary is inside the limit,
     * not outside it.
     */
    @Test
    public void aNameThatFitsExactlyIsKept() {
        String exact = repeat('x', 9);
        assertEquals(exact + '|' + exact,
                     TorrentDest.poolMembers(Arrays.asList(exact, exact), 19));
        assertEquals(exact + " (+1)", TorrentDest.poolMembers(Arrays.asList(exact, exact), 18));
    }

    /**
     * <p>A first name longer than the limit leaves no room for any name at all, and the
     * value still has to fit the limit while naming what is missing.
     */
    @Test
    public void aFirstNameOverTheLimitStillLeavesAFittingValue() {
        List<String> names = Arrays.asList(repeat('y', 300), "Banksy");
        String joined = TorrentDest.poolMembers(names, LIMIT);
        assertEquals("(+2)", joined);
        assertTrue(joined.length() <= LIMIT);
    }

    /**
     * <p>Whatever the pool, the value never runs past the limit the router enforces.
     */
    @Test
    public void theValueNeverExceedsTheLimit() {
        for (int count = 0; count <= 40; count++) {
            List<String> names = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                names.add(repeat('z', 1 + (i * 37) % 60));
            }
            String joined = TorrentDest.poolMembers(names, LIMIT);
            assertTrue("over the limit with " + count + " names (" + joined.length() + ')',
                       joined.length() <= LIMIT);
        }
    }

    /**
     * <p>A string of one character repeated, so the length cases read as their length.
     *
     * @param c the character to repeat
     * @param count how many times to repeat it
     * @return a string {@code count} characters long
     */
    private static String repeat(char c, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, c);
        return new String(chars);
    }
}
